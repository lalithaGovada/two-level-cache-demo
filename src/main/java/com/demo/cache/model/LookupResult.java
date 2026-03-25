package com.demo.cache.model;

/**
 * Lightweight value type capturing a single lookup's cache journey.
 * Exposed via the REST API so callers (and demos) can see which layer served the request.
 *
 * @param product     the resolved product (null if not found)
 * @param servedBy    which layer answered — "L1_CAFFEINE", "L2_REDIS", "L3_ELASTICSEARCH", or "NOT_FOUND"
 * @param latencyMs   wall-clock time for the full lookup in milliseconds
 */
public record LookupResult(Product product, String servedBy, long latencyMs) {

    public static LookupResult fromCaffeine(Product product, long latencyMs) {
        return new LookupResult(product, "L1_CAFFEINE", latencyMs);
    }

    public static LookupResult fromRedis(Product product, long latencyMs) {
        return new LookupResult(product, "L2_REDIS", latencyMs);
    }

    public static LookupResult fromElasticsearch(Product product, long latencyMs) {
        return new LookupResult(product, "L3_ELASTICSEARCH", latencyMs);
    }

    public static LookupResult notFound(long latencyMs) {
        return new LookupResult(null, "NOT_FOUND", latencyMs);
    }
}
