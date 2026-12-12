package com.urlshortener.limit;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RollingRateLimiterTest {
    @Test void admitsRequestsUpToLimitAndRejectsTheNextRequest() {
        AtomicLong clock = new AtomicLong();
        RollingRateLimiter limiter = new RollingRateLimiter(2, Duration.ofSeconds(10), clock::get);
        assertTrue(limiter.tryAcquire("192.0.2.1"));
        assertTrue(limiter.tryAcquire("192.0.2.1"));
        assertFalse(limiter.tryAcquire("192.0.2.1"));
        assertTrue(limiter.retryAfterSeconds("192.0.2.1") > 0);
    }
    @Test void expiresRequestsAtTheRollingWindowBoundary() {
        AtomicLong clock = new AtomicLong();
        RollingRateLimiter limiter = new RollingRateLimiter(1, Duration.ofSeconds(10), clock::get);
        assertTrue(limiter.tryAcquire("198.51.100.4"));
        assertFalse(limiter.tryAcquire("198.51.100.4"));
        clock.set(Duration.ofSeconds(10).toNanos());
        assertTrue(limiter.tryAcquire("198.51.100.4"));
    }
    @Test void keepsIndependentQuotasForDifferentClientKeys() {
        AtomicLong clock = new AtomicLong();
        RollingRateLimiter limiter = new RollingRateLimiter(1, Duration.ofMinutes(1), clock::get);
        assertTrue(limiter.tryAcquire("192.0.2.10"));
        assertFalse(limiter.tryAcquire("192.0.2.10"));
        assertTrue(limiter.tryAcquire("192.0.2.11"));
    }
    @Test void reportsRetryDelayRoundedUpToWholeSeconds() {
        AtomicLong clock = new AtomicLong();
        RollingRateLimiter limiter = new RollingRateLimiter(1, Duration.ofSeconds(10), clock::get);
        assertTrue(limiter.tryAcquire("203.0.113.7"));
        assertFalse(limiter.tryAcquire("203.0.113.7"));
        clock.set(Duration.ofMillis(1).toNanos());
        assertEquals(10, limiter.retryAfterSeconds("203.0.113.7"));
        clock.set(Duration.ofSeconds(1).toNanos());
        assertEquals(9, limiter.retryAfterSeconds("203.0.113.7"));
    }
}
