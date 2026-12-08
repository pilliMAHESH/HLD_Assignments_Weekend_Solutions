# Assignment 2 — Track A–E Think & Answer

## Track A — Speed
1. Average = hit rate × 1 ms + miss rate × 300 ms. At 95%: 15.95 ms; at 50%: 150.5 ms. Tail latency is still affected by misses.
2. Without jitter, all 10k keys expire together and create a DB load spike; random 0–10 seconds spreads expiration. It does not fully solve one hot-key stampedes.
3. Update DB first, then invalidate. Concurrent writers setting cache values may publish in reverse order. Deletion avoids publishing old snapshots but a slow cache-aside reader can still repopulate stale data; use versions, CDC or coordinated fill for stronger guarantees.
4. Cache a not-found sentinel for a short TTL, validate IDs, apply rate limits, or use a maintained Bloom filter. False positives may still reach DB; avoid long negative caching after new menu creation.
5. HASH supports per-item reads/updates and atomic HINCRBY. A JSON read-modify-write can lose concurrent increments unless CAS/transaction is used.
6. Yes, separate HINCRBY and HDEL allow negative quantities and racing adds/deletes. Use Lua for increment, conditional removal and expiry, as in the patch.
7. Menu cache is disposable. Active carts are user state; evicting loses work. Put cache on separate allkeys-LRU/LFU Redis and cart on noeviction or durable fallback.

## Track B — Protection
1. Send 5 requests just before the minute changes and 5 just after. Both fixed windows allow 5; sliding window counts all 10 in the same rolling 60 seconds and denies the last 5.
2. With an illustrative 100 bytes per ZSET member, 1000 requests cost ~100 KB per user plus overhead; measure actual encoding. Sliding counters approximate counts with fewer keys; token buckets use constant-sized state and permit controlled bursts.
3. INCR itself is atomic but INCR + EXPIRE has a crash gap, so the solution wraps both in Lua. Sliding log needs atomic trim, count, admit and expiry, otherwise concurrent servers may over-admit.
4. With a fresh random code every 30 seconds and three guesses each, probability per cycle is 3/1,000,000. Expected cycles ~333,333, or ~116 days continuously; approximately 80 days for 50% success. This is probabilistic, not guaranteed. Limit by phone, IP, device and daily sends; protect against abuse and don't log real codes.
5. Increment before checking so even a correct fourth guess is refused, and use atomic verification/consumption so concurrent requests cannot reuse a code.
6. Redis session logout deletes shared state (for all devices, index tokens by user and revoke them all). Stateless JWTs remain valid until expiry unless revocation is checked. Redis outage blocks Redis-backed auth; JWT verification may work while signing keys are available, but revocation may be unavailable.
7. Login and sensitive checkout should fail closed or use conservative fallback limits. Low-risk reads can fail open with local circuit breakers/limits. Balance abuse risk against availability.

## Track C — Correctness
1. DECR then compensate exposes temporary negative stock, complicates duplicate prevention and can crash before rollback. Atomically check stock, user membership, decrement and add buyer with Lua.
2. Redis executes scripts without interleaving other commands, so a huge loop blocks unrelated traffic and increases tail latency. Keep scripts bounded and short.
3. Expiry releases a lock after a crash. A slow owner can outlive its lease; another owner acquires it. Compare owner token and delete atomically; this prevents stale unlock but doesn't stop stale business writes.
4. SET rider:id:order orderId NX is sufficient for one conditional reservation. Use a lock/transaction for coordinated multi-step changes that cannot be represented by one atomic command. The solution uses NX in addition to the requested lock to avoid overwrite after lease expiry.
5. Async failover can lose a lock before replication. Redlock seeks a quorum across independent nodes with timing assumptions; clock drift, pauses and stale holders remain concerns for strict correctness. Use fencing tokens checked by the authoritative resource, or DB conditional transactions/consensus for critical invariants. Redis leases are acceptable for best-effort efficiency and bounded lab operations.
6. Record a purchase/reservation and a durable outbox event atomically (DB transaction or same-slot Redis Lua with durable recovery). Workers create orders using a unique saleId/userId key, ack after commit, and reconcile payment/stock. A separate enqueue after purchase has a crash gap.

## Track D — Real-time data
1. ZINCRBY is O(log N); top-K lookup O(log N + K), rather than aggregating a large order table for every request. Write amplification and memory buy fast reads.
2. ZUNIONSTORE with SUM can aggregate weekly boards, but retain them long enough. Calendar months do not align with weeks; use daily boards and union the dates in that month for accurate boundaries.
3. Equal scores use reverse lexicographical member order under ZREVRANGE/ZREVRANK. Store separate reach-time information or a carefully bounded composite score and use a deterministic secondary sort to rank the earlier achiever first.
4. Redis TTL applies to the whole GEO/ZSET key, not individual members. Separate heartbeat keys expire per rider; remove stale entries on search.
5. 50k / 5 = 10k location updates/s; two commands per update gives ~20k commands/s before queries. One Redis may handle it depending on CPU/network, but benchmark. Shard by city/region or geocells, search neighboring shards near boundaries, and handle rider movement.
6. Stale members accumulate in unsearched areas and increase memory/query work. Run periodic bounded sweeps or maintain a last-seen ZSET and remove expired members, with race-safe heartbeat verification.

## Track E — Events and integration
1. Pub/Sub is fine for transient notifications if clients can fetch current durable state; disconnected clients lose messages. Orders must survive consumer outages, so Streams retain records/pending state. Reconnect via status API or versioned replay.
2. Repeated notifications may be tolerable if versioned, but leaderboard increments, rider assignment, charges and external sends need deduplication. Persist a per-order state machine and operation-specific idempotency markers atomically with each effect. A marker set at the start alone is unsafe: a crash would suppress unfinished work.
3. Approximate MAXLEN trims in batches aligned with internal storage and is cheaper than exact trimming. It is not guaranteed safe for pending/unread records; track consumer progress and retain enough data.
4. Kafka provides partitioned scale with configurable durable retention, replication and broad independent replay/consumer ecosystem. Redis Streams are simpler for a small, low-latency queue already using Redis. Both can redeliver and need idempotent consumers.
5. Rate limiting first protects DB/Redis resources. Enqueue before clearing cart prevents a crash from erasing the only order intent. Crash after enqueue but before clear can cause duplicate checkout; stable idempotency key and durable atomic workflow fix it.
6. A poison message repeatedly fails due to invalid data or persistent business conditions. Inspect delivery counts, cap attempts for non-transient failures, atomically record in a DLQ before ack, alert and allow controlled replay. For rider unavailability, use bounded backoff and a business timeout instead of treating every temporary lack of capacity as poison.
