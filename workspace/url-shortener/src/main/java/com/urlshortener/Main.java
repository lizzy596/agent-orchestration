package com.urlshortener;

import com.urlshortener.cache.UrlCache;
import com.urlshortener.http.Routes;
import com.urlshortener.limit.RollingRateLimiter;
import com.urlshortener.metrics.ServiceMetrics;
import com.urlshortener.service.UrlService;
import com.urlshortener.store.SqliteUrlRepository;
import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

public final class Main {
    private static final Logger LOGGER = Logger.getLogger(Main.class.getName());

    private Main() { }

    public static void main(String[] args) throws Exception {
        Config config = Config.fromEnvironment();
        SqliteUrlRepository repository = new SqliteUrlRepository(config.databasePath());
        repository.initialize();

        ServiceMetrics metrics = new ServiceMetrics();
        UrlService service = new UrlService(repository,
                new UrlCache(config.cacheCapacity(), config.cacheTtl()), config.publicBaseUrl());
        RollingRateLimiter limiter = new RollingRateLimiter(100_000);
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", config.port()), 128);
        server.createContext("/", new Routes(service, limiter, metrics, config).handler());
        server.setExecutor(Executors.newFixedThreadPool(Math.max(4, Runtime.getRuntime().availableProcessors())));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(2);
            LOGGER.info("URL shortener stopped");
        }));
        server.start();
        LOGGER.info(() -> "URL shortener listening on port " + config.port());
    }
}
