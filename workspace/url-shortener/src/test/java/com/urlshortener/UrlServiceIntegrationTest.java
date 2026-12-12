package com.urlshortener;

import com.urlshortener.cache.UrlCache;
import com.urlshortener.service.UrlService;
import com.urlshortener.store.SqliteUrlRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UrlServiceIntegrationTest {
    private static final String PUBLIC_BASE_URL = "https://short.example";
    @TempDir Path temporaryDirectory;

    @Test void createsShortUrlsAndPersistsMappingsAcrossRepositoryRestart() {
        Path database = temporaryDirectory.resolve("urls.db");
        UrlService firstService = newService(database);
        var created = firstService.createUrl("https://example.com/a?x=1");
        assertTrue(created.shortCode().matches("[A-Za-z0-9]{8}"));
        assertEquals(PUBLIC_BASE_URL + "/" + created.shortCode(), created.shortUrl());
        assertEquals("https://example.com/a?x=1", newService(database).redirect(created.shortCode()).orElseThrow());
        assertEquals(1L, newService(database).getStats(created.shortCode()).orElseThrow().totalClicks());
    }

    @Test void rejectsUnsupportedOrUnsafeDestinationUrls() {
        UrlService service = newService(temporaryDirectory.resolve("validation.db"));
        assertThrows(IllegalArgumentException.class, () -> service.createUrl("javascript:alert(1)"));
        assertThrows(IllegalArgumentException.class, () -> service.createUrl("//example.com/path"));
        assertThrows(IllegalArgumentException.class, () -> service.createUrl("https://user:pass@example.com/"));
        assertThrows(IllegalArgumentException.class, () -> service.createUrl("https://example.com/\nmalicious"));
    }

    @Test void unknownCodesDoNotProduceStatsOrRedirects() {
        UrlService service = newService(temporaryDirectory.resolve("unknown.db"));
        assertTrue(service.redirect("AbCd1234").isEmpty());
        assertTrue(service.getStats("AbCd1234").isEmpty());
    }

    @Test void concurrentRedirectsIncrementClickCountWithoutLostUpdates() throws Exception {
        UrlService service = newService(temporaryDirectory.resolve("concurrent.db"));
        var created = service.createUrl("https://example.com/concurrent");
        int requestCount = 64;
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Callable<String>> requests = new ArrayList<>();
            for (int i = 0; i < requestCount; i++) requests.add(() -> service.redirect(created.shortCode()).orElseThrow());
            List<Future<String>> results = executor.invokeAll(requests);
            for (Future<String> result : results) assertEquals("https://example.com/concurrent", result.get());
        } finally { executor.shutdownNow(); }
        assertEquals(requestCount, service.getStats(created.shortCode()).orElseThrow().totalClicks());
    }

    @Test void cacheMissFallsBackToPersistentStorage() {
        Path database = temporaryDirectory.resolve("cache-fallback.db");
        UrlService service = newService(database);
        var created = service.createUrl("https://example.com/cache-fallback");
        UrlService freshService = newService(database);
        assertEquals("https://example.com/cache-fallback", freshService.redirect(created.shortCode()).orElseThrow());
        assertEquals(1L, freshService.getStats(created.shortCode()).orElseThrow().totalClicks());
    }

    @Test void differentConcurrentCreationsReceiveDistinctCodes() throws Exception {
        UrlService service = newService(temporaryDirectory.resolve("unique-codes.db"));
        int creationCount = 40;
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Callable<String>> creations = new ArrayList<>();
            for (int i = 0; i < creationCount; i++) {
                int index = i;
                creations.add(() -> service.createUrl("https://example.com/item/" + index).shortCode());
            }
            var codes = new java.util.HashSet<String>();
            for (Future<String> result : executor.invokeAll(creations)) assertTrue(codes.add(result.get()));
            assertEquals(creationCount, codes.size());
        } finally { executor.shutdownNow(); }
    }

    private UrlService newService(Path database) {
        SqliteUrlRepository repository = new SqliteUrlRepository(database);
        repository.initialize();
        return new UrlService(repository, new UrlCache(128, Duration.ofMinutes(5)), PUBLIC_BASE_URL);
    }
}
