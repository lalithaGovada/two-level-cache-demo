package com.demo.cache.service;

import com.demo.cache.config.RedisSubscriberConfig;
import com.demo.cache.model.LookupResult;
import com.demo.cache.model.Product;
import com.demo.cache.repository.ProductRepository;
import com.github.benmanes.caffeine.cache.Cache;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;

/**
 * ┌─────────────────────────────────────────────────────────────────┐
 * │              TWO-LEVEL CACHE — LOOKUP FLOW                      │
 * │                                                                 │
 * │  Request ──► L1 Caffeine ──hit──► return  (~0.1 ms)             │
 * │                  │                                              │
 * │                 miss                                            │
 * │                  ▼                                              │
 * │             L2 Redis ──hit──► backfill L1 ──► return (~2-5 ms)  │
 * │                  │                                              │
 * │                 miss                                            │
 * │                  ▼                                              │
 * │         L3 Elasticsearch ──► backfill L2 + L1 ──► return       │
 * └─────────────────────────────────────────────────────────────────┘
 *
 * Cache-aside (lazy loading) pattern: every miss at a higher layer
 * backfills that layer on the way back, keeping caches warm with zero
 * separate warming process.
 *
 * Invalidation:
 *  - TTL-based: Caffeine 30 s, Redis 10 min (configurable)
 *  - Event-driven: publish to Redis pub/sub → all instances evict immediately
 */
@Slf4j
@Service
public class ProductCacheService {

    // Redis key prefix — keeps product keys namespaced and easy to scan
    private static final String REDIS_KEY_PREFIX = "product:v1:";

    private final Cache<String, Product>    caffeineCache;
    private final RedisTemplate<String, Object> redisTemplate;
    private final ProductRepository         productRepository;

    // Micrometer counters — visible in Prometheus / Cloud Monitoring
    private final Counter l1HitCounter;
    private final Counter l2HitCounter;
    private final Counter l3HitCounter;
    private final Counter missCounter;

    public ProductCacheService(Cache<String, Product> caffeineCache,
                               RedisTemplate<String, Object> redisTemplate,
                               ProductRepository productRepository,
                               MeterRegistry meterRegistry) {
        this.caffeineCache    = caffeineCache;
        this.redisTemplate    = redisTemplate;
        this.productRepository = productRepository;

        this.l1HitCounter  = meterRegistry.counter("cache.hits", "layer", "L1_caffeine");
        this.l2HitCounter  = meterRegistry.counter("cache.hits", "layer", "L2_redis");
        this.l3HitCounter  = meterRegistry.counter("cache.hits", "layer", "L3_elasticsearch");
        this.missCounter   = meterRegistry.counter("cache.miss");
    }

    // -----------------------------------------------------------------------
    // Core lookup — cache-aside pattern
    // -----------------------------------------------------------------------

    /**
     * Look up a product by ID, walking L1 → L2 → L3 and backfilling on the way back.
     *
     * @param id product identifier
     * @return LookupResult indicating which layer served the response and the latency
     */
    public LookupResult getProduct(String id) {
        long start = System.currentTimeMillis();

        // ── L1: Caffeine ────────────────────────────────────────────────────
        Product cached = caffeineCache.getIfPresent(id);
        if (cached != null) {
            l1HitCounter.increment();
            log.debug("L1 hit  id={}", id);
            return LookupResult.fromCaffeine(cached, elapsed(start));
        }

        // ── L2: Redis ───────────────────────────────────────────────────────
        String redisKey = redisKey(id);
        ValueOperations<String, Object> ops = redisTemplate.opsForValue();

        Object redisRaw = ops.get(redisKey);
        if (redisRaw instanceof Product redisProduct) {
            l2HitCounter.increment();
            log.debug("L2 hit  id={}", id);
            // Backfill L1 asynchronously — the caller doesn't wait for this
            backfillCaffeineAsync(id, redisProduct);
            return LookupResult.fromRedis(redisProduct, elapsed(start));
        }

        // ── L3: Elasticsearch ───────────────────────────────────────────────
        return productRepository.findById(id)
                .map(esProduct -> {
                    l3HitCounter.increment();
                    log.debug("L3 hit  id={}", id);
                    backfillRedis(id, esProduct);
                    caffeineCache.put(id, esProduct);
                    return LookupResult.fromElasticsearch(esProduct, elapsed(start));
                })
                .orElseGet(() -> {
                    missCounter.increment();
                    log.debug("MISS    id={}", id);
                    return LookupResult.notFound(elapsed(start));
                });
    }

    // -----------------------------------------------------------------------
    // Write-through: save to ES, then invalidate caches
    // -----------------------------------------------------------------------

    /**
     * Persist a product to Elasticsearch and immediately invalidate it from
     * both cache layers so the next read fetches the fresh version.
     */
    public Product saveProduct(Product product) {
        Product saved = productRepository.save(product);
        invalidate(saved.getId());
        return saved;
    }

    // -----------------------------------------------------------------------
    // Invalidation
    // -----------------------------------------------------------------------

    /**
     * Evict a product from Caffeine + Redis on this instance, then publish
     * to the Redis pub/sub channel so every other instance evicts too.
     */
    public void invalidate(String id) {
        caffeineCache.invalidate(id);
        redisTemplate.delete(redisKey(id));

        // Notify all other instances via pub/sub
        redisTemplate.convertAndSend(RedisSubscriberConfig.INVALIDATION_CHANNEL, id);
        log.info("Invalidated id={} from L1+L2, published to channel", id);
    }

    /**
     * Called by {@link CacheInvalidationListener} when a remote invalidation
     * event arrives over the Redis pub/sub channel.
     * Only evicts Caffeine — the publishing instance already deleted from Redis.
     */
    public void evictLocalCaffeine(String id) {
        caffeineCache.invalidate(id);
        log.debug("Remote eviction received — cleared L1 for id={}", id);
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private void backfillCaffeineAsync(String id, Product product) {
        CompletableFuture.runAsync(() -> caffeineCache.put(id, product));
    }

    private void backfillRedis(String id, Product product) {
        redisTemplate.opsForValue().set(
                redisKey(id),
                product,
                Duration.ofMinutes(10)  // L2 TTL — longer than L1's 30 s
        );
    }

    private static String redisKey(String id) {
        return REDIS_KEY_PREFIX + id;
    }

    private static long elapsed(long startMs) {
        return System.currentTimeMillis() - startMs;
    }
}
