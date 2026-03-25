package com.demo.cache.controller;

import com.demo.cache.model.LookupResult;
import com.demo.cache.model.Product;
import com.demo.cache.service.ProductCacheService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;

/**
 * REST API for product lookups — deliberately thin, all logic lives in the service.
 *
 * Endpoints:
 *   GET  /api/products/{id}          — look up a product (walks L1 → L2 → L3)
 *   POST /api/products               — create/update a product (write-through + invalidate)
 *   DELETE /api/products/{id}/cache  — manually invalidate a product from both caches
 *
 * The response body includes a "servedBy" field so callers can see which cache layer
 * answered — useful for demos and understanding cache warm-up behaviour.
 */
@Slf4j
@RestController
@RequestMapping("/api/products")
@RequiredArgsConstructor
public class ProductController {

    private final ProductCacheService productCacheService;

    /**
     * Look up a product by ID.
     *
     * Example response when served from L1:
     * {
     *   "product": { "id": "abc123", "name": "Widget Pro", ... },
     *   "servedBy": "L1_CAFFEINE",
     *   "latencyMs": 0
     * }
     */
    @GetMapping("/{id}")
    public ResponseEntity<LookupResult> getProduct(@PathVariable String id) {
        log.info("GET /api/products/{}", id);
        LookupResult result = productCacheService.getProduct(id);
        if (result.product() == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(result);
    }

    /**
     * Create or update a product.
     * Persists to Elasticsearch and immediately invalidates both cache layers.
     */
    @PostMapping
    public ResponseEntity<Product> saveProduct(@RequestBody Product product) {
        if (product.getLastUpdated() == null) {
            product.setLastUpdated(Instant.now());
        }
        Product saved = productCacheService.saveProduct(product);
        log.info("Saved product id={}", saved.getId());
        return ResponseEntity.ok(saved);
    }

    /**
     * Manually evict a product from Caffeine + Redis.
     * Useful for testing or emergency cache busting.
     */
    @DeleteMapping("/{id}/cache")
    public ResponseEntity<Void> invalidate(@PathVariable String id) {
        log.info("Manual cache invalidation for id={}", id);
        productCacheService.invalidate(id);
        return ResponseEntity.noContent().build();
    }
}
