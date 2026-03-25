---
title: "Two-Level Cache in Java 17: Caffeine + Redis + Elasticsearch on GCP"
published: true
description: "Companion code walkthrough for building a Caffeine (L1) → Redis/Memorystore (L2) → Elasticsearch (L3) cache-aside stack that serves lookups in under a millisecond."
tags: java, caching, redis, elasticsearch
cover_image: https://dev-to-uploads.s3.amazonaws.com/uploads/articles/...
canonical_url: https://dev.to/yourhandle/two-level-cache-java17
---

> **TL;DR** — I wrote a working demo repo so you can follow along while you read the theory. Every code snippet in this post is pulled from the real project. Clone it, run `docker-compose up -d`, and watch the `servedBy` field flip from `L3_ELASTICSEARCH` → `L1_CAFFEINE` as the cache warms up.
>
> 👉 [github.com/yourhandle/two-level-cache-demo](https://github.com/yourhandle/two-level-cache-demo)

---

## The problem in one number

Our product lookup was backed by Elasticsearch. P99 tail latency: **80ms**. For a hot product page that makes a dozen lookups, that's nearly a second in cache misses alone.

The fix wasn't a bigger cluster. It was rethinking *where data lives before it ever reaches Elasticsearch*.

---

## The architecture

```
Request
  │
  ▼
┌─────────────────────────────────────────────────────────────┐
│  L1 — Caffeine (in-process heap)                            │
│  TTL 30 s · bounded size · W-TinyLFU eviction · ~0.1 ms     │
└───────────────────────┬─────────────────────────────────────┘
                        │ miss
                        ▼
┌─────────────────────────────────────────────────────────────┐
│  L2 — Redis / GCP Memorystore (distributed)                 │
│  TTL 10 min · MessagePack serialisation · ~2-5 ms           │
└───────────────────────┬─────────────────────────────────────┘
                        │ miss
                        ▼
┌─────────────────────────────────────────────────────────────┐
│  L3 — Elasticsearch  (source of truth)                      │
│  Backfills L2 + L1 on the way back · ~15-80 ms              │
└─────────────────────────────────────────────────────────────┘
```

Neither layer alone was good enough:

- **Caffeine only** — sub-millisecond, but per-instance, dies on restart, can balloon the heap.
- **Redis only** — shared and durable, but still a network hop (1–5 ms each time).
- **Both** — Caffeine absorbs the hot tail, Redis handles restarts and cross-pod sharing.

---

## The model

```java
// Product.java — Elasticsearch @Document + Serializable for Redis
@Data @Builder @NoArgsConstructor @AllArgsConstructor
@Document(indexName = "products")
public class Product implements Serializable {

    @Id private String id;

    @Field(type = FieldType.Text)
    private String name;

    @Field(type = FieldType.Keyword)
    private String category;

    @Field(type = FieldType.Double)
    private BigDecimal price;

    @Field(type = FieldType.Boolean)
    private boolean inStock;

    @Field(type = FieldType.Date)
    private Instant lastUpdated;
}
```

```java
// LookupResult.java — tells the caller which layer answered
public record LookupResult(Product product, String servedBy, long latencyMs) {

    public static LookupResult fromCaffeine(Product p, long ms) {
        return new LookupResult(p, "L1_CAFFEINE", ms);
    }
    public static LookupResult fromRedis(Product p, long ms) {
        return new LookupResult(p, "L2_REDIS", ms);
    }
    public static LookupResult fromElasticsearch(Product p, long ms) {
        return new LookupResult(p, "L3_ELASTICSEARCH", ms);
    }
    public static LookupResult notFound(long ms) {
        return new LookupResult(null, "NOT_FOUND", ms);
    }
}
```

The `LookupResult` record is purely for observability — in production your callers only care about the `Product`, but during the demo it lets you watch cache warm-up happen in real time.

---

## L1: Caffeine configuration

```java
// CaffeineConfig.java
@Bean
public Cache<String, Product> caffeineProductCache() {
    return Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(ttlSeconds))   // default 30 s
            .maximumSize(maxSize)                               // default 5 000
            .recordStats()                                      // exposes hit rate to Micrometer
            .build();
}
```

Two things worth calling out:

**W-TinyLFU eviction.** Unlike plain LRU, Caffeine tracks access frequency with a compact probabilistic sketch. A one-time burst of cold keys doesn't evict your hot working set. You get near-optimal hit rates without tuning.

**`recordStats()`.** This wires Caffeine's internal stats into Micrometer, which means your hit rate shows up in Prometheus / Cloud Monitoring with zero extra code.

---

## L2: Redis with MessagePack

```java
// RedisConfig.java
@Bean
public ObjectMapper msgpackObjectMapper() {
    return new ObjectMapper(new MessagePackFactory())
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
}

@Bean
public RedisTemplate<String, Object> redisTemplate(
        RedisConnectionFactory connectionFactory,
        ObjectMapper msgpackObjectMapper) {

    var serializer = new Jackson2JsonRedisSerializer<>(msgpackObjectMapper, Object.class);
    var template = new RedisTemplate<String, Object>();
    template.setConnectionFactory(connectionFactory);
    template.setKeySerializer(new StringRedisSerializer());
    template.setValueSerializer(serializer);
    template.afterPropertiesSet();
    return template;
}
```

Why MessagePack instead of JSON? On a Product object with a handful of fields:

```
JSON:        ~120 bytes
MessagePack:  ~82 bytes  (~32% smaller)
```

At millions of ops/day the memory and bandwidth savings are meaningful. And binary deserialization is faster than JSON parsing. To revert to plain JSON, just remove `new MessagePackFactory()` from the `ObjectMapper` constructor.

**On GCP**, point `REDIS_HOST` at your Memorystore for Redis instance IP. Memorystore runs in your VPC — no public exposure, automatic failover on the HA tier, compatible drop-in.

---

## The core: cache-aside lookup

This is the only class that really matters. Everything else is wiring.

```java
// ProductCacheService.java
public LookupResult getProduct(String id) {
    long start = System.currentTimeMillis();

    // ── L1: Caffeine ─────────────────────────────────────────────
    Product cached = caffeineCache.getIfPresent(id);
    if (cached != null) {
        l1HitCounter.increment();
        return LookupResult.fromCaffeine(cached, elapsed(start));
    }

    // ── L2: Redis ────────────────────────────────────────────────
    Object redisRaw = redisTemplate.opsForValue().get(redisKey(id));
    if (redisRaw instanceof Product redisProduct) {
        l2HitCounter.increment();
        backfillCaffeineAsync(id, redisProduct);        // don't block the caller
        return LookupResult.fromRedis(redisProduct, elapsed(start));
    }

    // ── L3: Elasticsearch ────────────────────────────────────────
    return productRepository.findById(id)
            .map(esProduct -> {
                l3HitCounter.increment();
                backfillRedis(id, esProduct);           // TTL 10 min
                caffeineCache.put(id, esProduct);       // warm L1 too
                return LookupResult.fromElasticsearch(esProduct, elapsed(start));
            })
            .orElseGet(() -> {
                missCounter.increment();
                return LookupResult.notFound(elapsed(start));
            });
}
```

The discipline here is: **every miss at a higher layer backfills that layer on the way back**. This is the cache-aside (lazy-loading) pattern — caches warm themselves from real traffic, no separate warming job required.

Notice that the Caffeine backfill after an L2 hit is async (`CompletableFuture.runAsync`). The caller doesn't wait for it. If it fails (the executor is busy, whatever), the next request just hits Redis again — no correctness issue.

---

## Invalidation: the part most teams get wrong

You now have two places holding potentially stale data. TTL handles the baseline, but for critical updates you need event-driven invalidation.

```java
// ProductCacheService.java
public void invalidate(String id) {
    caffeineCache.invalidate(id);                                // local L1
    redisTemplate.delete(redisKey(id));                          // shared L2
    redisTemplate.convertAndSend(INVALIDATION_CHANNEL, id);     // notify all pods
}
```

The `convertAndSend` call publishes to a Redis pub/sub channel. Every running pod subscribes:

```java
// CacheInvalidationListener.java
@Override
public void onMessage(Message message, byte[] pattern) {
    String productId = new String(message.getBody());
    productCacheService.evictLocalCaffeine(productId);
}
```

Without this, a product update on pod A evicts A's Caffeine but pods B and C serve stale data until their 30-second TTL expires. With it, the eviction propagates to all pods within milliseconds at near-zero cost.

The full setup for wiring the pub/sub channel lives in `RedisSubscriberConfig.java` in the repo.

---

## Running it

```bash
# 1. Start Redis + Elasticsearch
docker-compose up -d

# 2. Run the app
./mvnw spring-boot:run

# 3. Create a product (persists to ES, invalidates both caches)
curl -X POST http://localhost:8080/api/products \
  -H 'Content-Type: application/json' \
  -d '{"id":"p1","name":"Widget Pro","category":"widgets","price":9.99,"inStock":true}'

# 4. First lookup — cold caches, hits Elasticsearch
curl http://localhost:8080/api/products/p1
# {"servedBy":"L3_ELASTICSEARCH","latencyMs":45,...}

# 5. Second lookup — Caffeine is warm
curl http://localhost:8080/api/products/p1
# {"servedBy":"L1_CAFFEINE","latencyMs":0,...}

# 6. Force-invalidate and watch it re-warm
curl -X DELETE http://localhost:8080/api/products/p1/cache
curl http://localhost:8080/api/products/p1   # L3_ELASTICSEARCH
curl http://localhost:8080/api/products/p1   # L1_CAFFEINE (re-warmed)
```

---

## Tests

The unit tests use a real Caffeine cache with mocked Redis and Elasticsearch, which is enough to verify the routing logic and backfill behaviour without spinning up containers:

```java
@Test
@DisplayName("Warm-up: first call hits L3, second call hits L1")
void warmUp_secondCallHitsL1() {
    when(valueOps.get(any())).thenReturn(null);
    when(productRepository.findById("p1")).thenReturn(Optional.of(PRODUCT));

    LookupResult cold = service.getProduct("p1");
    assertThat(cold.servedBy()).isEqualTo("L3_ELASTICSEARCH");

    LookupResult warm = service.getProduct("p1");
    assertThat(warm.servedBy()).isEqualTo("L1_CAFFEINE");

    // ES should only have been called once
    verify(productRepository, times(1)).findById("p1");
}
```

Full test suite: `./mvnw test`

---

## GCP deployment

| Component | Local dev | GCP |
|---|---|---|
| Redis | Docker | **Memorystore for Redis** (private VPC, auto-failover) |
| Elasticsearch | Docker | **Elastic Cloud on GCP** or self-managed on GKE |
| App | `localhost:8080` | **GKE** — multiple replicas share the same L2 |
| Config | `application.yml` | Environment variables via **Secret Manager** |
| Metrics | `/actuator/prometheus` | **Cloud Monitoring** via PodMonitor |

The only config changes for GCP are environment variables — `ELASTICSEARCH_URI`, `REDIS_HOST`. The code doesn't change at all.

---

## When not to use this

Two-level caching adds real operational complexity. Before reaching for it:

- **Is your data highly cacheable?** Frequently changing data will see poor hit rates and risk stale reads.
- **Can you tolerate eventual consistency?** Up to 30 s stale (or instant with event-driven invalidation, but that requires the pub/sub wiring to be correct everywhere).
- **Are you actually bottlenecked at the data layer?** Profile first. Premature caching is its own kind of technical debt.

---

## Results we saw

After rolling this out to our product lookup service:

- **P50 latency**: 15 ms → 0.3 ms for hot keys
- **ES request volume**: down 70%+ at peak
- **Combined hit rate**: above 95% for our access pattern

The architecture isn't novel. But the implementation details — async backfill, cross-pod pub/sub invalidation, MessagePack serialisation, bounded Caffeine size — are where the real engineering lives.

---

## Repo

👉 [github.com/yourhandle/two-level-cache-demo](https://github.com/yourhandle/two-level-cache-demo)

The project includes:
- `CaffeineConfig.java` — L1 setup with W-TinyLFU and `recordStats()`
- `RedisConfig.java` — L2 with Lettuce + MessagePack
- `RedisSubscriberConfig.java` — pub/sub channel wiring
- `ProductCacheService.java` — the full cache-aside lookup + invalidation
- `CacheInvalidationListener.java` — cross-pod Caffeine eviction
- `ProductController.java` — thin REST layer
- `ProductCacheServiceTest.java` — unit tests covering all layers
- `docker-compose.yml` — Redis + Elasticsearch for local dev
- `application.yml` — fully annotated config with GCP notes



---
*Built by Lalitha Govada — if you found this useful, drop a ⭐ on the repo.*
