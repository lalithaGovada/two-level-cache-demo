package com.demo.cache.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.demo.cache.model.Product;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * L1 — In-process Caffeine cache configuration.
 *
 * W-TinyLFU eviction policy gives near-optimal hit rates by combining
 * a small admission window with a frequency-based main cache.
 *
 * TTL is deliberately short (default 30 s) because Caffeine lives per-instance.
 * Stale data in Caffeine only affects one pod, self-heals on next TTL expiry,
 * and can be force-evicted via the Redis pub/sub invalidation channel.
 *
 * Size is bounded so we never accidentally balloon the JVM heap.
 */
@Configuration
public class CaffeineConfig {

    @Value("${cache.l1.ttl-seconds:30}")
    private int ttlSeconds;

    @Value("${cache.l1.max-size:5000}")
    private int maxSize;

    @Bean
    public Cache<String, Product> caffeineProductCache() {
        return Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofSeconds(ttlSeconds))
                .maximumSize(maxSize)
                // Record stats so Micrometer / Actuator can expose hit-rate metrics
                .recordStats()
                .build();
    }
}
