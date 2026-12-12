package com.urlshortener.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.urlshortener.Config;
import com.urlshortener.limit.RollingRateLimiter;
import com.urlshortener.metrics.ServiceMetrics;
import com.urlshortener.service.UrlService;
import com.urlshortener.store.SqliteUrlRepository.StorageException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/** HTTP routing and protocol adaptation for the public API. */
public final class Routes {
    private static final Logger LOGGER = Logger.getLogger(Routes.class.getName());
    private static final int MAX_BODY_BYTES = 8_192;
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true);

    private final UrlService service;
    private final RollingRateLimiter limiter;
    private final ServiceMetrics metrics;
    private final Config config;

    public Routes(UrlService service, RollingRateLimiter limiter, ServiceMetrics metrics, Config config) {
        this.service = service;
        this.limiter = limiter;
        this.metrics = metrics;
        this.config = config;
    }

    public HttpHandler handler() { return this::handle; }

    private void handle(HttpExchange exchange) throws IOException {
        long started = System.nanoTime();
        String route = "other";
        int status = 500;
        try {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getRawPath();
            if ("GET".equals(method) && "/metrics".equals(path)) {
                route = "metrics";
                sendText(exchange, 200, "text/plain; version=0.0.4; charset=utf-8", metrics.prometheusText());
                status = 200;
                return;
            }
            if ("POST".equals(method) && "/api/v1/urls".equals(path)) {
                route = "create";
                if (!acquire(exchange, route, config.createLimit())) { status = 429; return; }
                create(exchange);
                status = 201;
                return;
            }
            String statsCode = statsCode(path);
            if ("GET".equals(method) && statsCode != null) {
                route = "stats";
                if (!acquire(exchange, route, config.statsLimit())) { status = 429; return; }
                stats(exchange, statsCode);
                status = 200;
                return;
            }
            String shortCode = redirectCode(path);
            if ("GET".equals(method) && shortCode != null) {
                route = "redirect";
                if (!acquire(exchange, route, config.redirectLimit())) { status = 429; return; }
                redirect(exchange, shortCode);
                status = 302;
                return;
            }
            if (path.startsWith("/api/v1/urls") || path.equals("/")) {
                sendError(exchange, 404, "not_found", "The requested resource was not found.");
                status = 404;
            } else if ("GET".equals(method) && path.matches("/[A-Za-z0-9]{1,32}")) {
                sendError(exchange, 404, "not_found", "The requested short URL was not found.");
                status = 404;
            } else {
                sendError(exchange, 404, "not_found", "The requested resource was not found.");
                status = 404;
            }
        } catch (BodyTooLargeException ex) {
            sendError(exchange, 413, "payload_too_large", "The request body exceeds the allowed size.");
            status = 413;
        } catch (UnsupportedMediaTypeException ex) {
            sendError(exchange, 415, "unsupported_media_type", "Content-Type must be application/json.");
            status = 415;
        } catch (IllegalArgumentException | JsonProcessingException ex) {
            sendError(exchange, 400, "invalid_request", "The request is malformed or contains invalid data.");
            status = 400;
        } catch (StorageException | RollingRateLimiter.CapacityExceededException ex) {
            LOGGER.log(Level.WARNING, "Temporary service dependency failure", ex);
            sendError(exchange, 503, "service_unavailable", "The service is temporarily unavailable.");
            status = 503;
        } catch (Exception ex) {
            LOGGER.log(Level.SEVERE, "Unhandled request failure", ex);
            try { sendError(exchange, 500, "internal_error", "An internal error occurred."); }
            catch (IOException ignored) { }
            status = 500;
        } finally {
            metrics.recordRequest(route, System.nanoTime() - started, status >= 400);
            exchange.close();
        }
    }

    private void create(HttpExchange exchange) throws IOException {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
            throw new UnsupportedMediaTypeException();
        }
        String body = readBody(exchange.getRequestBody(), exchange.getRequestHeaders().getFirst("Content-Length"));
        CreateRequest request = JSON.readValue(body, CreateRequest.class);
        if (request == null || request.destinationUrl() == null) throw new IllegalArgumentException("destinationUrl is required");
        UrlService.CreatedUrl created = service.createUrl(request.destinationUrl());
        exchange.getResponseHeaders().set("Location", created.shortUrl());
        sendJson(exchange, 201, Map.of("shortCode", created.shortCode(), "shortUrl", created.shortUrl()));
    }

    private void redirect(HttpExchange exchange, String code) throws IOException {
        var destination = service.redirect(code);
        if (destination.isEmpty()) {
            sendError(exchange, 404, "not_found", "The requested short URL was not found.");
            return;
        }
        exchange.getResponseHeaders().set("Location", destination.get());
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(302, -1);
    }

    private void stats(HttpExchange exchange, String code) throws IOException {
        var stats = service.getStats(code);
        if (stats.isEmpty()) {
            sendError(exchange, 404, "not_found", "The requested short URL was not found.");
            return;
        }
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        sendJson(exchange, 200, Map.of("shortCode", stats.get().shortCode(), "totalClicks", stats.get().totalClicks()));
    }

    private boolean acquire(HttpExchange exchange, String group, int limit) throws IOException {
        String key = clientAddress(exchange);
        if (limiter.tryAcquire(key, group, limit)) return true;
        metrics.recordRateLimitRejection(group);
        long retry = limiter.retryAfterSeconds(key, group);
        exchange.getResponseHeaders().set("Retry-After", Long.toString(retry));
        sendError(exchange, 429, "rate_limited", "Request rate limit exceeded.");
        return false;
    }

    private String clientAddress(HttpExchange exchange) {
        String peer = exchange.getRemoteAddress().getAddress().getHostAddress();
        if (config.trustedProxies().contains(peer)) {
            String forwarded = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                String first = forwarded.split(",", 2)[0].trim();
                try { return InetAddress.getByName(first).getHostAddress(); }
                catch (Exception ignored) { /* Treat malformed forwarded data as the trusted peer. */ }
            }
        }
        return peer;
    }

    private static String readBody(InputStream input, String contentLength) throws IOException {
        if (contentLength != null) {
            try { if (Long.parseLong(contentLength) > MAX_BODY_BYTES) throw new BodyTooLargeException(); }
            catch (NumberFormatException ex) { throw new IllegalArgumentException("Invalid Content-Length"); }
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > MAX_BODY_BYTES) throw new BodyTooLargeException();
            output.write(buffer, 0, read);
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    private static String statsCode(String path) {
        String prefix = "/api/v1/urls/";
        String suffix = "/stats";
        if (!path.startsWith(prefix) || !path.endsWith(suffix)) return null;
        String code = path.substring(prefix.length(), path.length() - suffix.length());
        return UrlService.isValidCode(code) ? code : null;
    }

    private static String redirectCode(String path) {
        if (path == null || path.length() != 9 || path.charAt(0) != '/') return null;
        String code = path.substring(1);
        return UrlService.isValidCode(code) ? code : null;
    }

    private static void sendJson(HttpExchange exchange, int status, Object value) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        byte[] bytes = JSON.writeValueAsBytes(value);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void sendError(HttpExchange exchange, int status, String code, String message) throws IOException {
        sendJson(exchange, status, Map.of("error", Map.of("code", code, "message", message)));
    }

    private static void sendText(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private record CreateRequest(String destinationUrl) { }
    private static final class BodyTooLargeException extends IOException { }
    private static final class UnsupportedMediaTypeException extends IOException { }
}
