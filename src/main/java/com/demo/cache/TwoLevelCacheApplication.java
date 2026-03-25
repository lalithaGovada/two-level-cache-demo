package com.demo.cache;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Two-Level Cache Demo
 * @author Lalitha Govada
 * Architecture: Caffeine (L1) → Redis / Memorystore (L2) → Elasticsearch (L3)
 *
 * Run locally:
 *   docker-compose up -d        # starts Redis + Elasticsearch
 *   ./mvnw spring-boot:run
 *
 * Then try:
 *   curl -X POST http://localhost:8080/api/products \
 *     -H 'Content-Type: application/json' \
 *     -d '{"id":"p1","name":"Widget Pro","category":"widgets","price":9.99,"inStock":true}'
 *
 *   curl http://localhost:8080/api/products/p1   # first call → L3_ELASTICSEARCH
 *   curl http://localhost:8080/api/products/p1   # second call → L1_CAFFEINE (~0ms)
 */
@SpringBootApplication
public class TwoLevelCacheApplication {

    public static void main(String[] args) {
        SpringApplication.run(TwoLevelCacheApplication.class, args);
    }
}
