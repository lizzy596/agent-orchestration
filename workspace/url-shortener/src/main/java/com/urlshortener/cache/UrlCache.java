package com.urlshortener.cache;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/** Bounded, TTL-based cache of immutable short-code to destination mappings. */
public final class UrlCache {
    private record Entry(String destination, long expiresAtNanos) { }

    private final int capacity;
    private final long ttlNanos;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final ReentrantLock lock = new ReentrantLock();

    public UrlCache(int capacity, Duration ttl) {
        if (capacity < 1 || ttl == null || ttl.isZero() || ttl.isNegative()) {
            throw new IllegalArgumentException("Cache capacity and TTL must be positive");
        }
        this.capacity = capacity;
        this.ttlNanos = ttl.toNanos();
    }

    public Optional<String> get(String shortCode) {
        lock.lock();
        try {
            Entry entry = entries.get(shortCode);
            if (entry == null) return Optional.empty();
            if (System.nanoTime() - entry.expiresAtNanos() >= 0) {
                entries.remove(shortCode);
                return Optional.empty();
            }
            return Optional.of(entry.destination());
        } finally {
            lock.unlock();
        }
    }

    public void put(String shortCode, String destination) {
        lock.lock();
        try {
            long expiresAt = System.nanoTime() + ttlNanos;
            entries.put(shortCode, new Entry(destination, expiresAt));
            while (entries.size() > capacity) {
                Map.Entry<String, Entry> eldest = entries.entrySet().iterator().next();
                entries.remove(eldest.getKey());
            }
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        lock.lock();
        try { return entries.size(); }
        finally { lock.unlock(); }
    }
}
