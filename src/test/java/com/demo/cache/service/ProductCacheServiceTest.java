package com.demo.cache.service;

import com.demo.cache.model.LookupResult;
import com.demo.cache.model.Product;
import com.demo.cache.repository.ProductRepository;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for the two-level cache lookup logic.
 *
 * Strategy:
 *  - Real Caffeine cache (in-memory, 5 s TTL)
 *  - Mocked Redis and Elasticsearch
 *  - Validates correct layer routing and backfill behaviour
 */
@ExtendWith(MockitoExtension.class)
class ProductCacheServiceTest {

    @Mock private RedisTemplate<String, Object> redisTemplate;
    @Mock private ValueOperations<String, Object>  valueOps;
    @Mock private ProductRepository productRepository;

    private Cache<String, Product> caffeineCache;
    private ProductCacheService    service;

    private static final Product PRODUCT = Product.builder()
            .id("p1")
            .name("Widget Pro")
            .category("widgets")
            .price(new BigDecimal("9.99"))
            .inStock(true)
            .lastUpdated(Instant.now())
            .build();

    @BeforeEach
    void setUp() {
        caffeineCache = Caffeine.newBuilder()
                .expireAfterWrite(java.time.Duration.ofSeconds(5))
                .maximumSize(100)
                .build();

        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        service = new ProductCacheService(
                caffeineCache,
                redisTemplate,
                productRepository,
                new SimpleMeterRegistry()
        );
    }

    // -----------------------------------------------------------------------
    // L1 — Caffeine
    // -----------------------------------------------------------------------

    @Test
    @DisplayName("L1 hit: returns from Caffeine without touching Redis or ES")
    void l1Hit_returnsCachedProduct() {
        caffeineCache.put("p1", PRODUCT);

        LookupResult result = service.getProduct("p1");

        assertThat(result.servedBy()).isEqualTo("L1_CAFFEINE");
        assertThat(result.product()).isEqualTo(PRODUCT);
        verifyNoInteractions(productRepository);
        verify(valueOps, never()).get(any());
    }

    // -----------------------------------------------------------------------
    // L2 — Redis
    // -----------------------------------------------------------------------

    @Test
    @DisplayName("L2 hit: returns from Redis and backfills Caffeine")
    void l2Hit_returnsFromRedisAndBackfillsCaffeine() throws InterruptedException {
        when(valueOps.get("product:v1:p1")).thenReturn(PRODUCT);

        LookupResult result = service.getProduct("p1");

        assertThat(result.servedBy()).isEqualTo("L2_REDIS");
        assertThat(result.product()).isEqualTo(PRODUCT);
        verifyNoInteractions(productRepository);

        // Give the async backfill a moment to complete
        Thread.sleep(100);
        assertThat(caffeineCache.getIfPresent("p1")).isEqualTo(PRODUCT);
    }

    // -----------------------------------------------------------------------
    // L3 — Elasticsearch
    // -----------------------------------------------------------------------

    @Test
    @DisplayName("L3 hit: returns from ES, backfills Redis and Caffeine")
    void l3Hit_returnsFromESAndBackfillsBothLayers() {
        when(valueOps.get("product:v1:p1")).thenReturn(null);
        when(productRepository.findById("p1")).thenReturn(Optional.of(PRODUCT));

        LookupResult result = service.getProduct("p1");

        assertThat(result.servedBy()).isEqualTo("L3_ELASTICSEARCH");
        assertThat(result.product()).isEqualTo(PRODUCT);

        // Caffeine should be populated synchronously
        assertThat(caffeineCache.getIfPresent("p1")).isEqualTo(PRODUCT);

        // Redis backfill should have been called
        verify(valueOps).set(eq("product:v1:p1"), eq(PRODUCT), any());
    }

    // -----------------------------------------------------------------------
    // Complete miss
    // -----------------------------------------------------------------------

    @Test
    @DisplayName("Miss: product not found in any layer returns NOT_FOUND")
    void completeMiss_returnsNotFound() {
        when(valueOps.get(any())).thenReturn(null);
        when(productRepository.findById("p1")).thenReturn(Optional.empty());

        LookupResult result = service.getProduct("p1");

        assertThat(result.servedBy()).isEqualTo("NOT_FOUND");
        assertThat(result.product()).isNull();
    }

    // -----------------------------------------------------------------------
    // Warm-up: second call is faster
    // -----------------------------------------------------------------------

    @Test
    @DisplayName("Warm-up: first call hits L3, second call hits L1")
    void warmUp_secondCallHitsL1() {
        when(valueOps.get(any())).thenReturn(null);
        when(productRepository.findById("p1")).thenReturn(Optional.of(PRODUCT));

        // Cold call
        LookupResult cold = service.getProduct("p1");
        assertThat(cold.servedBy()).isEqualTo("L3_ELASTICSEARCH");

        // Warm call — L1 should answer now
        LookupResult warm = service.getProduct("p1");
        assertThat(warm.servedBy()).isEqualTo("L1_CAFFEINE");

        // ES should only have been called once
        verify(productRepository, times(1)).findById("p1");
    }

    // -----------------------------------------------------------------------
    // Invalidation
    // -----------------------------------------------------------------------

    @Test
    @DisplayName("Invalidate: evicts from Caffeine and Redis, publishes pub/sub event")
    void invalidate_evictsBothLayersAndPublishes() {
        caffeineCache.put("p1", PRODUCT);

        service.invalidate("p1");

        assertThat(caffeineCache.getIfPresent("p1")).isNull();
        verify(redisTemplate).delete("product:v1:p1");
        verify(redisTemplate).convertAndSend(eq("product:invalidate"), eq("p1"));
    }
}
