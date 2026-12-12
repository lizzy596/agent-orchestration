package com.urlshortener.metrics;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/** Low-cardinality counters and timers grouped by route. */
public final class ServiceMetrics {
    private static final class RouteMetrics {
        final LongAdder requests = new LongAdder();
        final LongAdder errors = new LongAdder();
        final LongAdder latencyNanos = new LongAdder();
        final LongAdder cacheHits = new LongAdder();
        final LongAdder cacheMisses = new LongAdder();
        final LongAdder rateLimited = new LongAdder();
    }

    private final ConcurrentHashMap<String, RouteMetrics> routes = new ConcurrentHashMap<>();
    private RouteMetrics route(String group) { return routes.computeIfAbsent(group, ignored -> new RouteMetrics()); }

    public void recordRequest(String group, long durationNanos, boolean error) {
        RouteMetrics metrics = route(group);
        metrics.requests.increment();
        metrics.latencyNanos.add(Math.max(0, durationNanos));
        if (error) metrics.errors.increment();
    }
    public void recordCacheHit() { route("redirect").cacheHits.increment(); }
    public void recordCacheMiss() { route("redirect").cacheMisses.increment(); }
    public void recordRateLimitRejection(String group) { route(group).rateLimited.increment(); }

    public String prometheusText() {
        StringBuilder out = new StringBuilder();
        out.append("# TYPE urlshortener_requests_total counter\n");
        out.append("# TYPE urlshortener_errors_total counter\n");
        out.append("# TYPE urlshortener_request_latency_nanos_total counter\n");
        out.append("# TYPE urlshortener_cache_hits_total counter\n");
        out.append("# TYPE urlshortener_cache_misses_total counter\n");
        out.append("# TYPE urlshortener_rate_limit_rejections_total counter\n");
        for (Map.Entry<String, RouteMetrics> entry : routes.entrySet()) {
            String group = escape(entry.getKey());
            RouteMetrics m = entry.getValue();
            metric(out, "urlshortener_requests_total", group, m.requests.sum());
            metric(out, "urlshortener_errors_total", group, m.errors.sum());
            metric(out, "urlshortener_request_latency_nanos_total", group, m.latencyNanos.sum());
            metric(out, "urlshortener_cache_hits_total", group, m.cacheHits.sum());
            metric(out, "urlshortener_cache_misses_total", group, m.cacheMisses.sum());
            metric(out, "urlshortener_rate_limit_rejections_total", group, m.rateLimited.sum());
        }
        return out.toString();
    }

    private static void metric(StringBuilder out, String name, String group, long value) {
        out.append(name).append("{route=\"").append(group).append("\"} ").append(value).append('\n');
    }
    private static String escape(String value) { return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n"); }
}
