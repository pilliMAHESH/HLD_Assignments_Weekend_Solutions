# QuickBite Redis keyspace registry

Braces below denote placeholders, not literal Redis Cluster hash tags. Owners are track labels; add actual member names during the group review.

| Key pattern | Type | Example | TTL | Owner | Written by | Read by | Why no TTL? |
|---|---|---|---|---|---|---|---|
| `menu:{restaurantId}` | STRING JSON | `menu:r1` | 60–70 s | A | MenuCache.getMenu | MenuCache.getMenu | — |
| `cart:{userId}` | HASH | `cart:9876543210` | 30 min sliding | A | Cart.addItem/clear | Cart.items/view, Checkout | — |
| `lock:menu:{restaurantId}` | STRING token | `lock:menu:r1` | 2 s | A | MenuCache.getMenuProtected | same | — |
| `rl:fixed:{userId}:{window}` | STRING counter | `rl:fixed:u1:29812345` | window seconds, typically 60 s | B | RateLimiter.fixedWindow | same | — |
| `rl:sliding:{userId}` | ZSET | `rl:sliding:u1` | window ms, typically 60 s | B | RateLimiter.slidingWindow | same | — |
| `otp:{phone}` | STRING code | `otp:9876543210` | 120 s | B | OtpAuth.requestOtp/verifyOtp | verifyOtp | — |
| `otp:cooldown:{phone}` | STRING | `otp:cooldown:9876543210` | 30 s | B | OtpAuth.requestOtp | requestOtp | — |
| `otp:attempts:{phone}` | STRING counter | `otp:attempts:9876543210` | 120 s | B | OtpAuth.verifyOtp/requestOtp | verifyOtp | — |
| `session:{token}` | HASH | `session:uuid` | 30 min sliding | B | OtpAuth.verifyOtp/session/logout | session, Checkout | — |
| `sale:{saleId}:stock` | STRING counter | `sale:biryani:stock` | none | C | FlashSale.start/buy | remaining/buy | Authoritative lab stock; delete after sale closes and reconciles |
| `sale:{saleId}:buyers` | SET | `sale:biryani:buyers` | none | C | FlashSale.start/buy | buy/buyerCount | Preserve one-per-user guarantee until settlement |
| `lock:{name}` | STRING token | `lock:rider:ravi` | caller TTL, 5 s for assignment | C | RiderLock.tryLock/unlock | same | — |
| `rider:{riderId}:order` | STRING order ID | `rider:ravi:order` | none | C | RiderLock.assignRider/release | assignRider | Clear only when delivery ends; reconcile stale assignments |
| `lb:restaurants:{year}-W{week}` | ZSET | `lb:restaurants:2026-W49` | 8 days sliding | D | Leaderboard.recordOrder | top/rankOf | — |
| `riders:geo` | GEO/ZSET | `riders:geo` | none | D | NearbyRiders.updateLocation/goOffline/nearby | nearby | Shared index; per-rider heartbeat and lazy removal |
| `rider:{riderId}:alive` | STRING | `rider:ravi:alive` | 30 s | D | NearbyRiders.updateLocation/goOffline | nearby | — |
| `order:{orderId}:status` | Pub/Sub channel | `order:ord_1:status` | n/a | E | LiveUpdates.publish | LiveUpdates.listen | Channel stores no state |
| `orders:stream` | STREAM | `orders:stream` | none, approximate MAXLEN 100000 | E | OrderPipeline.add/ensureGroup/ack/claimStuck | readNew/claimStuck/pendingCount | Durable queue semantics require controlled retention, not TTL |

## Memory estimate

Given 1M daily users, 200k daily orders, 20k restaurants, 50k riders. Peak concurrent key counts and sizes are illustrative planning assumptions, not measured `MEMORY USAGE` results. Actual Redis encoding, allocator, key length, payload and data distribution affect memory. Decimal MB below.

| Pattern | Assumed live keys or entries | Estimated bytes per key/entry | Total MB |
|---|---:|---:|---:|
| Menu | 20,000 | 4,096 | 81.92 |
| Session | 200,000 | 256 | 51.20 |
| Cart | 100,000 | 512 | 51.20 |
| Fixed window | 20,000 | 128 | 2.56 |
| Sliding window | 100,000 | 512 | 51.20 |
| OTP, attempts, cooldown | 30,000 | 128 | 3.84 |
| Flash-sale stock/buyers | 100 stocks + 10,000 members | 128/80 | 0.81 |
| Menu and rider locks | 5,000 | 160 | 0.80 |
| Rider assignment | 20,000 | 160 | 3.20 |
| Leaderboards | 40,000 members | 100 | 4.00 |
| GEO index | 50,000 members | 100 | 5.00 |
| Alive keys | 50,000 | 128 | 6.40 |
| Stream | 100,000 entries | 512 | 51.20 |
| **Total estimated data** | | | **314.33 MB** |

Allow ~2–3× headroom for overhead, bursts, clients, replication/persistence buffers and copy-on-write during persistence; start capacity planning with 1–2 GB usable memory per primary for this illustrative mix, then validate with load tests and split critical data from cache. Replicas need their own memory. Use `redis-cli MEMORY USAGE menu:r1`, `redis-cli MEMORY USAGE orders:stream SAMPLES 0`, `redis-cli INFO memory`, and safe `SCAN` to replace estimates with measurements. For shared data structures, divide measured total by member count to estimate per-member usage.
