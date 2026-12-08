# Assignment 2 — System design answers

## 1. Memory and eviction
The key registry estimates ~314 MB of live data under stated assumptions; actual usage needs measurement. Budget 1–2 GB of primary memory initially with headroom and separate instances where appropriate. `noeviction` rejects writes when memory is exhausted but does not silently delete critical keys. `allkeys-lru` may evict any key, including the order stream, stock and locks; that is unacceptable for correctness. `volatile-lru` selects only expiring keys, but sessions, rate limits and active locks also expire and may be critical. Use noeviction for correctness and queue workloads, and allkeys-lru (or LFU) for a dedicated disposable cache. Set alerting on memory growth, rejected writes, queue lag, and eviction rate. Trade-off: noeviction sacrifices write availability rather than silently violating invariants.

## 2. Persistence
Menus and leaderboard projections can be reconstructed from a database or event log; missing live Pub/Sub updates cannot be reconstructed from Pub/Sub itself. Lost sessions log users out, lost carts inconvenience users, lost limits permit excess requests, and lost locks, flash-sale reservations and queued orders can violate correctness. RDB snapshots recover only the state at the most recent snapshot. AOF everysec reduces typical loss to around one second in normal crash scenarios, but does not provide a zero-loss guarantee, particularly during failover. Use AOF plus tested backups and replication for the lab queue, but authoritative sale/order state should be durably recorded in a transactional database with outbox, idempotent consumers and reconciliation. Trade-off: stronger durability raises write latency and operational cost.

## 3. Redis is unavailable for two minutes

| Feature | Lab behavior | Production fallback |
|---|---|---|
| Menu cache | Redis command fails | Fail open to DB with circuit breaker and bounded load; stale local cache if available |
| Cart | Reads/writes fail | Show temporary failure; do not silently lose cart; optionally persist in DB |
| Rate limiter | Check fails | Fail closed for login/payment/checkout or enforce strict local fallback; fail open only for low-risk traffic |
| OTP/sessions | Login/auth fails | Fail closed; never authenticate without evidence |
| Flash sale | Purchase fails | Fail closed; do not guess available stock |
| Rider lock | Assignment fails | Fail closed, retry via durable queue or authoritative DB conditional update |
| Leaderboard | Ranking fails | Display cached/stale ranking or omit widget |
| Nearby riders | Location updates/search fail | Show stale map with timestamp or retry; don't assign using unverified stale availability |
| Live updates | SSE subscribers stop receiving | Reconnect with backoff and fetch authoritative current order status |
| Order queue | Enqueue/read/ack fail | Do not report success unless durably accepted; DB outbox or return 503 and retry with stable idempotency key |

Trade-off: feature-specific degraded modes preserve availability for read-only views while preventing unsafe writes or unauthorized access.

## 4. Replicas and Redis Cluster
(a) Replicas are useful for stale-tolerant menu reads, leaderboards and approximate rider display. Read-your-write cart/session reads, OTP verification, rate limit decisions, stock checks, lock ownership, dispatch and stream consumer group mutations belong on the primary. Async replication means a recent write may be invisible on a replica. (b) The lab stock and buyers keys do not contain literal braces, so their hash slots may differ; use `sale:{biryani}:stock` and `sale:{biryani}:buyers` with the sale ID in actual braces. Redis Cluster requires all keys used by a Lua script or multi-key command to be in the same slot. (c) The starter OTP flow deletes OTP/attempt keys together if implemented as multi-key DEL. The solution's OTP Lua scripts also touch multiple keys, including the session key; use common phone hash tags, split session creation into a separate recoverable step or redesign the session token lookup. Flash-sale start uses separate calls, and cart/limiter scripts use a single key. Single-key atomicity does not automatically extend across shards. Trade-off: distribution increases capacity but limits atomic multi-key operations; grouping hot keys may create hotspots.

## 5. Hot keys
200,000 reads per minute = ~3,333 average GET/s for one menu, with a potentially much higher opening-second burst. One shard handles that key; adding cluster shards doesn't distribute the key itself. A local L1 cache with a short TTL and invalidation reduces Redis traffic and avoids extra network round trips. Alternatively, maintain several independently hashed read copies with consistent version/invalidation and randomly distribute reads. Combine TTL jitter, single-flight refill, request coalescing and rate limiting to avoid a DB stampede. Measure per-key throughput and network bandwidth rather than assuming failure at a fixed QPS. Trade-off: cache replicas and L1 caches can serve briefly stale values after menu updates.

## 6. One Redis or several?
First separate disposable menu cache from the stream and correctness-critical state: an eviction storm must not remove pending orders or stock. Put queue workloads on persistence-enabled noeviction Redis with dedicated memory and operational alerts; use a disposable cache with eviction enabled. Separate auth/rate limits from locks/flash sales where traffic and security boundaries demand it, and isolate GEO/leaderboard if they create hotspots. Separate logical DB numbers on the same server do not isolate CPU, memory or failure domains; use separate instances/clusters for that. Trade-off: isolation reduces blast radius but adds infrastructure, cost and operational complexity.

## 7. Alternatives
- Order queue: Redis Streams are simple for moderate short-retention workflows; Kafka offers durable partitioned replay and independent consumer groups at scale; RabbitMQ/SQS provide managed or broker-native work queues and delivery controls.
- Sessions: Redis enables shared mutable sessions and immediate revocation; JWT enables stateless verification but needs short expiries or a revocation mechanism for immediate logout.
- Rider search: Redis GEO offers fast radius searches for live points; PostGIS supports durable rich spatial queries; Elasticsearch supports search-oriented geo filters and ranking.
- Locks: Redis leases are fast but failover/expiry can violate exclusivity; etcd/ZooKeeper support consensus-backed coordination, and Postgres row locks or unique constraints protect transactional business invariants.

## Integration correctness beyond the lab
The patch follows the requested starter flow, not a production exactly-once guarantee. XADD-before-cart-clear prevents a lost order from a crash before enqueue, but concurrent or retried checkouts can create duplicates; use a stable idempotency key and an atomic order/outbox transaction. Workers are at-least-once: persist order step state, deduplicate leaderboard increments by order ID, reserve riders with durable conditional state, use a lease/claim timeout longer than processing or renew ownership, and ack only after durable completion. The demo's `MAXLEN ~ 100000` may trim pending or unread entries under overload, so production retention must respect consumer lag and pending entries. Pub/Sub is a notification channel, not authoritative status: persist versioned state and replay/reconcile on reconnect. OTP demo logging is for local simulation only, not production.
