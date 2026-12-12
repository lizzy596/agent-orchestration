package com.urlshortener;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/** Validated runtime configuration read from environment variables. */
public record Config(
        String publicBaseUrl,
        Path databasePath,
        int port,
        int cacheCapacity,
        Duration cacheTtl,
        int rateLimitWindowSeconds,
        int createLimit,
        int redirectLimit,
        int statsLimit,
        Set<String> trustedProxies) {

    public static Config fromEnvironment() {
        String publicUrl = required("PUBLIC_BASE_URL");
        String normalized = publicUrl.endsWith("/") ? publicUrl.substring(0, publicUrl.length() - 1) : publicUrl;
        validatePublicBaseUrl(normalized);
        return new Config(
                normalized,
                Path.of(env("DATABASE_PATH", "./data/urls.db")),
                positiveInt("PORT", 8080, 65535),
                positiveInt("CACHE_CAPACITY", 10_000, 1_000_000),
                Duration.ofSeconds(positiveInt("CACHE_TTL_SECONDS", 300, 86_400)),
                positiveInt("RATE_LIMIT_WINDOW_SECONDS", 60, 86_400),
                positiveInt("RATE_LIMIT_CREATE", 30, 1_000_000),
                positiveInt("RATE_LIMIT_REDIRECT", 300, 1_000_000),
                positiveInt("RATE_LIMIT_STATS", 60, 1_000_000),
                Arrays.stream(env("TRUSTED_PROXIES", "").split(","))
                        .map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toUnmodifiableSet()));
    }

    private static void validatePublicBaseUrl(String value) {
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme();
            if (!uri.isAbsolute() || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                throw new IllegalArgumentException("PUBLIC_BASE_URL must be an absolute HTTP(S) URL without credentials, query, or fragment");
            }
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid PUBLIC_BASE_URL", ex);
        }
    }

    private static int positiveInt(String name, int defaultValue, int maximum) {
        try {
            int value = Integer.parseInt(env(name, Integer.toString(defaultValue)));
            if (value < 1 || value > maximum) throw new IllegalArgumentException(name + " must be between 1 and " + maximum);
            return value;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(name + " must be an integer", ex);
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must be set");
        return value.trim();
    }

    private static String env(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value.trim();
    }
}
