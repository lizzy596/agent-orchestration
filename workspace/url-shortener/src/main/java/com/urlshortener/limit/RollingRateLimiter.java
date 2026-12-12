package com.urlshortener.limit;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/** Exact rolling-window limiter. A single monitor makes checking and recording atomic. */
public final class RollingRateLimiter {
    public static final class CapacityExceededException extends RuntimeException {
        public CapacityExceededException() { super("Rate limiter is at capacity"); }
    }

    private static final class Bucket {
        private final ArrayDeque<Long> timestamps = new ArrayDeque<>();
        private long lastSeen;
    }

    private final int maxRequests;
    private final long windowNanos;
    private final LongSupplier ticker;
    private final int maxKeys;
    private final Map<String, Bucket> buckets = new HashMap<>();

    public RollingRateLimiter(int maxRequests, Duration window) {
        this(maxRequests, window, System::nanoTime, 100_000);
    }

    public RollingRateLimiter(int maxRequests, Duration window, LongSupplier ticker) {
        this(maxRequests, window, ticker, 100_000);
    }

    public RollingRateLimiter(int maxKeys) {
        this(Integer.MAX_VALUE, Duration.ofMinutes(1), System::nanoTime, maxKeys);
    }

    public RollingRateLimiter(int maxRequests, Duration window, LongSupplier ticker, int maxKeys) {
        if (maxRequests < 1 || window == null || window.isZero() || window.isNegative() || maxKeys < 1) {
            throw new IllegalArgumentException("Rate limiter settings must be positive");
        }
        this.maxRequests = maxRequests;
        this.windowNanos = window.toNanos();
        this.ticker = Objects.requireNonNull(ticker);
        this.maxKeys = maxKeys;
    }

    public boolean tryAcquire(String key) { return tryAcquire(key, maxRequests); }

    public synchronized boolean tryAcquire(String key, int limit) {
        Objects.requireNonNull(key, "key");
        if (limit < 1) throw new IllegalArgumentException("limit must be positive");
        long now = ticker.getAsLong();
        Bucket bucket = buckets.get(key);
        if (bucket == null) {
            reclaimIdle(now);
            if (buckets.size() >= maxKeys) throw new CapacityExceededException();
            bucket = new Bucket();
            buckets.put(key, bucket);
        }
        prune(bucket, now);
        bucket.lastSeen = now;
        if (bucket.timestamps.size() >= limit) return false;
        bucket.timestamps.addLast(now);
        return true;
    }

    public synchronized long retryAfterSeconds(String key) {
        Bucket bucket = buckets.get(key);
        if (bucket == null || bucket.timestamps.isEmpty()) return 1;
        long now = ticker.getAsLong();
        prune(bucket, now);
        if (bucket.timestamps.isEmpty()) return 1;
        long remaining = windowNanos - Math.max(0, now - bucket.timestamps.peekFirst());
        if (remaining <= 0) return 1;
        return Math.max(1, (remaining + 999_999_999L) / 1_000_000_000L);
    }

    public synchronized boolean tryAcquire(String key, String routeGroup, int limit) {
        return tryAcquire(routeGroup + "\u0000" + key, limit);
    }

    public synchronized long retryAfterSeconds(String key, String routeGroup) {
        return retryAfterSeconds(routeGroup + "\u0000" + key);
    }

    public synchronized int trackedKeyCount() { return buckets.size(); }

    private void prune(Bucket bucket, long now) {
        while (!bucket.timestamps.isEmpty() && now - bucket.timestamps.peekFirst() >= windowNanos) {
            bucket.timestamps.removeFirst();
        }
    }

    private void reclaimIdle(long now) {
        if (buckets.size() < maxKeys) return;
        Iterator<Map.Entry<String, Bucket>> iterator = buckets.entrySet().iterator();
        while (iterator.hasNext()) {
            Bucket bucket = iterator.next().getValue();
            prune(bucket, now);
            if (bucket.timestamps.isEmpty() && now - bucket.lastSeen >= windowNanos) iterator.remove();
        }
    }
}
