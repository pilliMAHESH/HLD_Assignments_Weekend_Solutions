# Assignment 2 — Redis implementation explained

This walkthrough is organized by feature, in the same order as the assignment. Read the commented Java method, reproduce its Redis commands locally, then rebuild the method without looking at the answer. Use a **disposable local Redis instance**; several exercises mutate or delete keys.

## 0. Shared infrastructure

```mermaid
flowchart LR
    C[Browser] -->|HTTP| A[App.java]
    A -->|Redis commands| R[(Redis)]
    A -->|Cache miss| D[FakeDb]
    A -->|XADD| R
    R -->|XREADGROUP / XAUTOCLAIM| W[KitchenWorker]
    W -->|GEO, locks, rankings, PUBLISH| R
    R -->|SUBSCRIBE| A
    A -->|SSE| C
```

| File/method | Responsibility and reason |
|---|---|
| `App.main`, `route` | Starts a virtual-thread HTTP server and dispatches to feature classes. Keeping the API layer separate makes each feature independently testable. `startRiderSimulator` refreshes mock rider coordinates and heartbeats. |
| `Redis.call`, `borrow` | Borrows a TCP socket from a bounded 64-connection pool, sends one command, reads one reply, returns healthy sockets and discards failed ones. Reusing sockets avoids a TCP handshake per operation. |
| `Redis.write`, `read` | Encodes RESP2 arrays/bulk strings and decodes reply prefixes: `+` string, `-` error, `:` integer, `$` bulk string, `*` array. `SET name QuickBite` is sent as an array of three bulk strings. |
| `Redis.eval` | Sends `EVAL`, Lua source, key count, KEYS and ARGV. Redis executes scripts without interleaving commands from other clients. Atomic execution is not automatic rollback if a script errors after a write. |
| `Redis.subscribe` | Uses a dedicated TCP connection and reads subscription replies separately from normal requests. A RESP2 subscription socket cannot simply be returned to the ordinary command pool. |
| `FakeDb` | In-memory menus, restaurant/rider fixtures and 300 ms simulated menu read. It is not a shared persistent database across JVMs. |
| `Http`, `Json`, `DemoPage` | Maps errors to HTTP responses, parses and serializes local JSON, and provides a simplified browser demo. |

## A1 — Menu cache (`MenuCache.java`)

**Problem:** the menu is read much more often than it changes. A database query on every request overloads the source of truth. Cache-aside keeps the database authoritative while Redis handles repeated reads.

| Method | How it works and why |
|---|---|
| `key` | `menu:{restaurantId}` identifies one menu; deterministic naming lets every API instance share the same cache. |
| `getMenu` | `GET`; if a value exists return `Result(json,true)`. Otherwise call `FakeDb.getMenu`, return null for unknown restaurant, serialize and `SET ... EX` with 60–70 second TTL. TTL bounds staleness and random jitter spreads expirations. |
| `updatePrice` | Change FakeDb first; if successful `DEL` the cache key. The next read reconstructs the current menu instead of trying to coordinate every possible cache writer. |
| `getMenuProtected` | On a miss, use `SET lock:menu:r1 token NX PX 2000`. Only the lock owner rebuilds while others wait 50 ms and retry; compare token before releasing. This reduces stampedes without an unbounded wait. |

```bash
redis-cli GET menu:r1
redis-cli TTL menu:r1
```

Try two GETs to `/restaurants/r1/menu`, then PUT a price and repeat. Observe `X-Cache` and elapsed time. At 95% hit rate, illustrative average latency is `0.95*1 + 0.05*300 = 15.95 ms`; measure real values locally. Cache invalidation is not a transaction with FakeDb, so a slow concurrent reader can still repopulate stale data. For production, consider versions/CDC, negative caching and bounded single-flight loading. The normal endpoint uses `getMenu`, not `getMenuProtected`; invoke the latter separately for the stretch exercise.

## A2 — Shopping cart (`Cart.java`)

**Problem:** item quantities change independently. A JSON GET/modify/SET round trip can overwrite another request's change. A Redis hash supports per-field mutation.

`cart:{userId}` has fields `itemId -> quantity`. `addItem` validates the item and nonzero delta. The Lua script performs `HINCRBY`; if the resulting quantity is nonpositive, `HDEL` removes the field and the method returns zero. It then refreshes the entire hash expiry to 1800 seconds. Doing all three commands atomically prevents one request deleting a field another just incremented. `items` parses alternating `HGETALL` fields and values; `clear` uses DEL; `view` adds server-authoritative prices, total, and TTL.

```bash
redis-cli HINCRBY cart:practice masala-dosa 2
redis-cli HGETALL cart:practice
redis-cli EXPIRE cart:practice 1800
redis-cli TTL cart:practice
```

Use `POST /cart/practice/items` with `{ "itemId": "masala-dosa", "qty": 2 }`, then decrease by three and verify the quantity is removed. The expiry is sliding on mutations, not ordinary reads. Production checkout must account for simultaneous cart edits and price changes.

## B1 — Rate limiter (`RateLimiter.java`)

**Problem:** a per-JVM counter fails when requests are spread across servers. Redis provides one shared limit of five checkout attempts per 60 seconds.

| Method | How it works and why |
|---|---|
| `check` | Selects the sliding-window implementation for real checkout. |
| `fixedWindow` | Computes epoch-second/window bucket and `rl:fixed:user:bucket`. Lua atomically increments and sets the TTL on first hit. Compares count against limit and calculates time to the next boundary. No orphan counter if the process crashes after INCR. |
| `slidingWindow` | Uses `rl:sliding:user` ZSET. Removes scores at or before `now-window`, counts remaining entries, adds a unique request ID scored by current milliseconds if below limit, and refreshes PEXPIRE. Otherwise reads oldest score to calculate Retry-After. The whole decision is atomic. |
| `Decision` | Returns allowed, remaining and retryAfterSeconds; the HTTP adapter uses 429 and Retry-After for rejection. |

Fixed windows can admit five calls just before a minute ends and five just afterward. Sliding windows prevent that burst by tracking the last 60 seconds. UUID members prevent same-millisecond writes replacing each other. `ZREMRANGEBYSCORE`, `ZCARD`, `ZADD` and `ZRANGE ... WITHSCORES` are all used in the Lua script.

```bash
redis-cli ZRANGE rl:sliding:practice 0 -1 WITHSCORES
redis-cli PTTL rl:sliding:practice
```

Call the demo limiter six times quickly. The sixth should be rejected. Compare `?algo=fixed&user=practice` with `?user=practice`. In production use trusted time across instances, define fail-open/closed per risk, and consider token buckets for very high limits.

## B2 — OTP and shared sessions (`OtpAuth.java`)

**Problem:** codes must expire and be single-use, resend requests must be throttled, and login must work across API instances.

| Method | How it works and why |
|---|---|
| `requestOtp` | `SecureRandom` generates six digits; Lua sets `otp:cooldown:phone` with NX EX 30, stores the code at `otp:phone` EX 120, resets attempts. Atomic cooldown prevents concurrent requests issuing multiple codes. |
| `verifyOtp` | Lua increments attempts and sets the first attempt TTL. Attempt four is locked even if the code is correct. Missing code → EXPIRED; wrong code → WRONG_CODE. Success consumes code and counter, creates `session:token` hash (phone, createdAt), expires after 1800 s. Atomic script makes single-use verification safe under concurrency. |
| `session` | Looks up token hash and refreshes expiry within one script; returns null for absent token. Active sessions slide, inactive sessions expire. |
| `logout` | DEL session token; all servers stop recognizing it. |

```bash
redis-cli --scan --pattern 'otp:*'
redis-cli --scan --pattern 'session:*'
```

Request an OTP through the demo; inspect TTL and attempt count. Try wrong codes then verify a fresh correct code and attempt replay. Test the returned token with `/auth/me` before and after logout. The code is deliberately visible in this local lab; never log/return real OTPs or store them in plaintext without appropriate safeguards. Add per-phone/day and per-IP abuse controls. Related multi-key Lua scripts would require colocated hash tags or redesign for Redis Cluster.

## C1 — Flash sale (`FlashSale.java`)

**Problem:** hundreds of concurrent purchase requests race for limited inventory. Need stock >= 0 and at most one purchase per buyer.

`start` initializes `sale:id:stock` and clears `sale:id:buyers`. `buyNaive` reads membership and stock then writes each separately; with stock=1, two workers can both read 1, both set 0 and both report success. It is intentionally unsafe for comparison. `buy` sends the Lua script that checks SISMEMBER, GET stock, DECR and SADD without interleaving. Returns `ALREADY_BOUGHT`, `SOLD_OUT` or `OK`. `remaining` reads stock; `buyerCount` uses SCARD.

```mermaid
flowchart TD
    A[Buy request] --> B{Already in buyers set?}
    B -->|Yes| C[ALREADY_BOUGHT]
    B -->|No| D{Stock positive?}
    D -->|No| E[SOLD_OUT]
    D -->|Yes| F[DECR stock and SADD user]
    F --> G[OK]
```

Run the naive and atomic paths concurrently against a disposable sale with 100 plates. Verify successful unique buyers <= 100 and `remaining + buyers = 100` for the atomic implementation. `DECR` by itself is atomic but cannot enforce both membership and stock invariant. Cluster keys need a common hash tag, e.g. `sale:{biryani}:stock` and `sale:{biryani}:buyers`. Production also needs durable reservation/checkout records, expiry/reconciliation and payment failure handling. No TTL on the demo sale keys because the reset controls lifecycle; do not leave unlimited historical sale keys in production.

## C2 — Rider lock (`RiderLock.java`)

**Problem:** concurrent dispatchers on different JVMs may assign the same rider. A Java `synchronized` block only protects one process.

`tryLock` uses SET NX PX with a UUID token, returning null if another dispatcher owns the lease. PX is milliseconds and expires even if a process crashes. `unlock` compares stored token with supplied token and deletes only if equal in Lua. An expired holder cannot delete a newer owner's lock. `assignRider` tries candidate IDs nearest first; after acquiring a short lease, `SET rider:id:order orderId NX` records the active assignment. `finally` releases the temporary lease. `release` deletes active order when delivery completes.

```bash
redis-cli SET lock:practice token-A NX PX 5000
redis-cli SET lock:practice token-B NX PX 5000
redis-cli PTTL lock:practice
```

The second command returns nil while A holds the lock. After expiry B can acquire it; A must not be able to unlock B. Note that SET NX on the assignment key itself suffices for this particular single-key uniqueness operation. The additional lease demonstrates a wider critical section. Production correctness requires ownership-aware assignment release, recovery of orphan assignments and potentially fencing tokens or database constraints; Redis lease expiry/failover alone does not guarantee external side-effect ordering.

## D1 — Restaurant leaderboard (`Leaderboard.java`)

**Problem:** repeated `COUNT(*) ... GROUP BY ... ORDER BY` over millions of orders is expensive. Incremental ZSET scores maintain ordering as orders arrive.

`thisWeek` constructs `lb:restaurants:year-Wweek` with ISO week-based year. `recordOrder` uses ZINCRBY board 1 restaurantId and refreshes eight-day TTL. `top` uses ZREVRANGE board 0 n-1 WITHSCORES, maps flat member/score pairs into Entry objects and ranks from 1. `rankOf` uses ZREVRANK (zero-based) plus ZSCORE, returning null if absent. A new weekly key provides a natural reset; ties use Redis member ordering. Increment/rank are O(log N); retrieving top K is O(log N + K).

```bash
redis-cli ZINCRBY lb:practice 1 r1
redis-cli ZINCRBY lb:practice 5 r2
redis-cli ZREVRANGE lb:practice 0 9 WITHSCORES
redis-cli ZREVRANK lb:practice r1
```

Increment a restaurant repeatedly and observe rank changes. Production workers should deduplicate order IDs before incrementing; the lab may count retries twice. Rank and score are separate reads, so a concurrent write can make their combination transiently inconsistent.

## D2 — Nearby riders (`NearbyRiders.java`)

**Problem:** repeatedly scanning all rider coordinates is expensive. A geographic index enables radius search, but offline riders should be excluded.

`updateLocation` uses GEOADD riders:geo longitude latitude riderId (longitude first), followed by SET rider:id:alive 1 EX 30. `nearby` uses GEOSEARCH FROMLONLAT ... BYRADIUS ... km ASC WITHDIST, skips riders without alive key, lazily ZREM stale members and returns up to the limit. `goOffline` removes both member and heartbeat. Redis GEO uses a sorted set internally and has no per-member TTL, hence the separate heartbeat key. Nearby means online and in range, not necessarily free: RiderLock checks assignment.

```bash
redis-cli GEOADD riders:practice 77.6245 12.9352 ravi
redis-cli GEOSEARCH riders:practice FROMLONLAT 77.6260 12.9340 BYRADIUS 5 km ASC WITHDIST
```

Use a five-kilometer search; remove a rider's heartbeat and verify that the next search excludes it. Production designs may partition geographically and periodically sweep inactive riders. Separate update/heartbeat/cleanup commands can race with a new heartbeat; combine relevant operations atomically or use a version check.

## E1 — Live status (`LiveUpdates.java`)

**Problem:** a kitchen worker and customer-facing server run in different processes. The worker needs to fan out an update to every API server currently connected to the customer's stream.

`channel` creates `order:orderId:status`. `publish` serializes orderId/status/at and uses PUBLISH. Return value is subscriber count, not proof of processing. `listen` subscribes with a dedicated connection; waits 15 seconds, calls `onIdle` for keep-alive or `onMessage` for the event, then closes when DELIVERED or client departure. `App.streamLive` formats events as SSE and flushes; the listener interface keeps HTTP details out of the Redis feature.

```bash
# Terminal 1
redis-cli SUBSCRIBE order:ord_practice:status
# Terminal 2
redis-cli PUBLISH order:ord_practice:status '{"status":"PREPARING"}'
```

Publish with the subscriber connected, then disconnect and publish again. Reconnect: the lost message is not replayed. Unlike the in-memory replay history in Assignment 1, Pub/Sub is transient; production order tracking requires a current durable snapshot or stream replay. Never use Pub/Sub as the only order-processing queue.

## E2 — Reliable order queue (`OrderPipeline.java`)

**Problem:** checkout must reply fast, and an order must survive a worker disconnect. Streams retain entries; consumer groups distribute work and track unacknowledged deliveries.

| Method | How it works and why |
|---|---|
| `ensureGroup` | XGROUP CREATE stream group 0 MKSTREAM; BUSYGROUP means initialization already happened. `0` reads from the start of retained history. |
| `add` | XADD MAXLEN ~ 100000 * plus field/value pairs; server creates a timestamp-sequence ID. Approximate trim is efficient but can remove unprocessed entries, so production must monitor pending/lag. |
| `readNew` | XREADGROUP GROUP kitchen worker COUNT count BLOCK timeout STREAMS orders:stream >. `>` selects entries never delivered to this group. A timeout maps to empty list. |
| `ack` | XACK removes the delivered entry from the group's pending list; it does not delete retained stream data. Call only after successful processing. |
| `claimStuck` | XAUTOCLAIM with minimum idle time and cursor 0-0, parses entries returned. Another worker can recover a crash before acknowledgement. Production should iterate returned cursors where necessary. |
| `pendingCount`, `parseRead`, `parseEntries` | XPENDING exposes in-flight/unacked count; parsers convert nested RESP arrays to `Entry(id,fields)` records. |

```bash
redis-cli XGROUP CREATE orders:practice kitchen 0 MKSTREAM
redis-cli XADD orders:practice '*' orderId ord_practice total 258
redis-cli XREADGROUP GROUP kitchen w1 COUNT 1 STREAMS orders:practice '>'
redis-cli XPENDING orders:practice kitchen
# After the required idle time, reclaim using a different consumer:
redis-cli XAUTOCLAIM orders:practice kitchen w2 15000 0-0 COUNT 1
# Replace the placeholder with the actual returned stream ID:
redis-cli XACK orders:practice kitchen STREAM_ID
```

The delivery model is at least once: if work succeeds but XACK fails, a new worker may repeat it. Production needs idempotent business side effects, dead-letter policy, durable persistence and retention based on consumer progress. Streams are not an exactly-once queue.

## I1 — Checkout (`Checkout.java`)

**Problem:** combine previously independent features in one API workflow without making the customer wait for cooking/delivery.

1. `OtpAuth.session(token)` retrieves the user phone; missing session returns 401. Authentication precedes rate-limiting or data access.
2. `RateLimiter.check(user)` rejects excess attempts with 429 and retryAfterSeconds.
3. `Cart.items(user)` rejects empty cart; verify every item belongs to one restaurant using `FakeDb.restaurantOf`. Compute total from authoritative prices.
4. Generate order ID and ensure consumer group; `OrderPipeline.MAIN.add` appends orderId, userId, restaurantId, items JSON and total.
5. Clear cart **after** enqueue, then `LiveUpdates.publish(orderId,"PLACED")`. Clearing first risks losing the only copy of the order if enqueue fails.
6. Return 202, order ID, total, status and live URL. Accepted means queued, not delivered.

The operations are not one atomic transaction: crash after XADD but before cart clear can duplicate a retry; concurrent checkout can race; Pub/Sub may lose PLACED before a browser subscribes. A production checkout should use a scoped idempotency key, database transaction/outbox, durable status and versioned cart snapshot.

## I2 — Kitchen worker (`KitchenWorker.java`)

**Problem:** orders need asynchronous handling and crash recovery across worker processes.

```mermaid
flowchart TD
    R[Reclaim old pending entries] --> Q{Any recovered?}
    Q -->|No| N[Block for new entries]
    Q -->|Yes| P[Process entry]
    N --> P
    P --> A[ACCEPTED + leaderboard]
    A --> B[PREPARING]
    B --> C[Find and reserve nearby rider]
    C -->|None| F[Leave pending for retry]
    C -->|Assigned| D[OUT_FOR_DELIVERY]
    D --> E[DELIVERED; release rider]
    E --> X[XACK]
    X --> R
    F --> R
```

`main` ensures group, calls claimStuck (15s) before readNew (5s wait), processes a batch, acknowledges only after `process` succeeds. `--crash` exits after reading without acknowledgement. `process` publishes ACCEPTED, increments the leaderboard, sleeps, publishes PREPARING, searches GEO radius, calls RiderLock, publishes OUT_FOR_DELIVERY and DELIVERED, releases rider in finally. No free rider throws, leaving the entry pending. `stepMs` controls simulation delay.

Start the app, create a test order, and start `./run.sh worker w9 --crash` before another worker to demonstrate unacknowledged work. Then start a normal worker; after the idle threshold it can reclaim the order. Observe XPENDING and logs. Multiple workers can accidentally claim a live entry whose idle time exceeds 15s (especially sequential batches); tune/renew leases. Retried leaderboard updates and order events are not fully idempotent. Production should record monotonic durable state, deduplicate side effects, handle stuck riders and route poison messages to a DLQ after bounded retries.

## How to verify

```bash
docker compose up -d
docker compose exec redis redis-cli ping
./run.sh check
./run.sh
```

The Redis smoke checker is included. This is not the instructor's separate 55-case group grader. The complete Java code and smoke checker compile with Java 21; Redis runtime was not available during preparation. If using the original group repository, retain its own `checks/Check.java` for formal grading. `KEYS.md`, `DESIGN.md` and `TRACK-ANSWERS.md` provide the remaining design and theory deliverables. Record real timings and group review history yourself.
