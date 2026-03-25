# Two-Level Cache Demo — Java 17 / Spring Boot / GCP

> Caffeine (L1 in-process) → Redis / Memorystore (L2 distributed) → Elasticsearch (L3 source of truth)

Companion code for the blog post **"How I Built a Two-Level Cache to Serve Millions of Lookups in Under a Millisecond"**.

Every design decision in the code maps directly to a section of that article — read them side-by-side.

---

## Architecture

```
Request
  │
  ▼
┌─────────────────────────────────────────────────────────────┐
│  L1 — Caffeine (in-process heap cache)                      │
│  TTL: 30 s   |   Max size: 5 000 entries per instance       │
│  Hit latency: ~0.1 ms  ✓  No network call                   │
└───────────────────────┬─────────────────────────────────────┘
                        │ miss
                        ▼
┌─────────────────────────────────────────────────────────────┐
│  L2 — Redis / GCP Memorystore (distributed cache)           │
│  TTL: 10 min  |  Shared across all pods                     │
│  Serialisation: MessagePack (binary, ~35% smaller than JSON)│
│  Hit latency: ~2–5 ms  ✓  Survives pod restarts             │
└───────────────────────┬─────────────────────────────────────┘
                        │ miss
                        ▼
┌─────────────────────────────────────────────────────────────┐
│  L3 — Elasticsearch (source of truth)                       │
│  Hit latency: 15–80 ms                                      │
│  Backfills L2 and L1 on the way back                        │
└─────────────────────────────────────────────────────────────┘
```

**Cache-aside pattern** — every layer-miss backfills that layer on the return path. No separate warming job needed.

**Cross-instance invalidation** — when a product is updated, a Redis pub/sub event propagates the eviction to every running pod's Caffeine heap within milliseconds.

---

## Project layout

```
src/main/java/com/demo/cache/
├── TwoLevelCacheApplication.java       # entry point
├── config/
│   ├── CaffeineConfig.java             # L1 — Caffeine bean, W-TinyLFU, TTL, size bounds
│   ├── RedisConfig.java                # L2 — Lettuce + MessagePack serialisation
│   └── RedisSubscriberConfig.java      # pub/sub channel wiring for cross-pod invalidation
├── model/
│   ├── Product.java                    # Elasticsearch @Document + Serializable
│   └── LookupResult.java               # record: product + servedBy + latencyMs
├── repository/
│   └── ProductRepository.java          # Spring Data ES repository (L3)
├── service/
│   ├── ProductCacheService.java        # ← THE CORE — cache-aside lookup + invalidation
│   └── CacheInvalidationListener.java  # Redis pub/sub → local Caffeine eviction
└── controller/
    └── ProductController.java          # GET / POST / DELETE /api/products

src/test/java/com/demo/cache/service/
└── ProductCacheServiceTest.java        # unit tests, real Caffeine + mocked Redis/ES
```

---

## Running locally

### Prerequisites
- Java 17+
- Docker + Docker Compose
- Maven 3.9+

### 1. Start Redis + Elasticsearch

```bash
docker-compose up -d
```

This starts:
| Container | Port | Purpose |
|---|---|---|
| `demo-redis` | 6379 | L2 cache |
| `demo-elasticsearch` | 9200 | L3 source of truth |

Optional UIs (Redis Commander + Kibana):
```bash
docker-compose --profile tools up -d
# Redis Commander → http://localhost:8081
# Kibana          → http://localhost:5601
```

### 2. Run the application

```bash
./mvnw spring-boot:run
```

### 3. Try it — watch the cache layers in action

**Create a product (persists to ES, invalidates caches):**
```bash
curl -X POST http://localhost:8080/api/products \
  -H 'Content-Type: application/json' \
  -d '{
    "id": "p1",
    "name": "Widget Pro",
    "category": "widgets",
    "price": 9.99,
    "inStock": true,
    "description": "The finest widget money can buy"
  }'
```

**First lookup — cold cache, hits Elasticsearch (L3):**
```bash
curl http://localhost:8080/api/products/p1
# → { "servedBy": "L3_ELASTICSEARCH", "latencyMs": 45, ... }
```

**Second lookup — warm Caffeine, sub-millisecond (L1):**
```bash
curl http://localhost:8080/api/products/p1
# → { "servedBy": "L1_CAFFEINE", "latencyMs": 0, ... }
```

**Force-invalidate and see the cache re-warm:**
```bash
curl -X DELETE http://localhost:8080/api/products/p1/cache

curl http://localhost:8080/api/products/p1   # L3_ELASTICSEARCH
curl http://localhost:8080/api/products/p1   # L1_CAFFEINE (re-warmed)
```

### 4. Run tests

```bash
./mvnw test
```

---

## GCP deployment notes

| Component | Local | GCP |
|---|---|---|
| Redis | Docker container | **Memorystore for Redis** (managed, private VPC) |
| Elasticsearch | Docker container | **Elastic Cloud on GCP** or self-managed on GKE |
| App | `localhost:8080` | **GKE** pods — multiple replicas share the same Redis L2 |
| Config | `application.yml` | Environment variables injected via **GCP Secret Manager** |
| Metrics | `/actuator/prometheus` | **Cloud Monitoring** via PodMonitor scrape config |

**Environment variables for GCP:**
```bash
ELASTICSEARCH_URI=https://your-cluster.es.io:9243
ELASTICSEARCH_USERNAME=elastic
ELASTICSEARCH_PASSWORD=<from Secret Manager>
REDIS_HOST=10.x.x.x          # Memorystore private IP
L1_TTL_SECONDS=30
L1_MAX_SIZE=5000
```

**Why Memorystore?**
- Fully managed — no Redis cluster ops
- Private VPC peering — no public exposure
- Automatic failover for HA tier
- Compatible drop-in: just set `REDIS_HOST`

---

## Key design decisions

### Caffeine W-TinyLFU eviction
Caffeine uses a variant of the TinyLFU admission policy. Unlike plain LRU, it tracks access frequency with a compact sketch, so a one-time burst of cold keys doesn't evict your hot working set. In practice this gives near-optimal hit rates.

### MessagePack over JSON for Redis
```
{"id":"p1","name":"Widget Pro","price":9.99}
  JSON:       ~50 bytes
  MessagePack: ~35 bytes  (~30% smaller)
```
At millions of ops/day the difference in network and memory is measurable. Swap back to JSON by removing `MessagePackFactory` from `RedisConfig.msgpackObjectMapper()`.

### Cross-instance Caffeine invalidation via pub/sub
Without this, a product update on pod A evicts A's Caffeine but pods B, C, D keep serving stale data until their TTL expires (up to 30 s). The Redis pub/sub channel pushes the eviction to every instance in milliseconds at near-zero cost.

### TTL strategy
| Layer | TTL | Rationale |
|---|---|---|
| Caffeine L1 | 30 s | Short — per-instance, stale data only affects one pod |
| Redis L2 | 10 min | Longer — shared, survives restarts, reduces ES load |
| Elasticsearch | permanent | Source of truth, no TTL |

---

## Metrics

Hit-rate and latency metrics are exposed at `/actuator/prometheus`:

```
cache_hits_total{layer="L1_caffeine"}
cache_hits_total{layer="L2_redis"}
cache_hits_total{layer="L3_elasticsearch"}
cache_miss_total
```

In production, these feed a Cloud Monitoring dashboard to observe the hit-rate distribution as the cache warms up after a new deployment.

---

## License

MIT

## Author
Built by **Lalitha Govada**
