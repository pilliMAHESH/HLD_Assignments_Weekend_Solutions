# Assignment 2 — QuickBite on Redis

All ten Redis features and checkout/worker integration are implemented in `src/`. Uses Java 21, Redis 7 and a minimal RESP2 client, without Maven or Spring.

```bash
docker compose up -d
docker compose exec redis redis-cli ping
./run.sh check          # bundled smoke checks, or original checker if supplied
./run.sh                # http://localhost:8080
```

Start workers in separate terminals from the same directory:

```bash
./run.sh worker w1
./run.sh worker w2
```

A crash-mode demonstration requires starting a worker with `./run.sh worker w9 --crash` and having it receive an order. Another worker can reclaim the unacknowledged entry after approximately 15 seconds. The app simulates rider heartbeats. On Windows use `run.cmd` instead of `./run.sh`.

| Track | Java files | Redis concepts |
|---|---|---|
| A | MenuCache, Cart | cache-aside, TTL jitter, stampede protection, hash, sliding expiry |
| B | RateLimiter, OtpAuth | fixed and sliding windows, Lua, OTP expiry and sessions |
| C | FlashSale, RiderLock | atomic stock decrement and uniqueness, token-owned expiring locks |
| D | Leaderboard, NearbyRiders | sorted-set ranking, GEO radius query, heartbeat |
| E | LiveUpdates, OrderPipeline | Pub/Sub, SSE, streams, consumer groups, ACK and reclaim |
| Integration | Checkout, KitchenWorker | authenticated checkout, queued work, rider assignment |

## Documentation

- [IMPLEMENTATION.md](docs/IMPLEMENTATION.md): method-by-method walkthrough of all ten features, checkout, worker and RESP client, why each approach was chosen, command examples, failure modes and practice steps.

- [KEYS.md](docs/KEYS.md): key registry and illustrative memory estimate.
- [DESIGN.md](docs/DESIGN.md): answers to the seven team design questions.
- [TRACK-ANSWERS.md](docs/TRACK-ANSWERS.md): feature-level questions and trade-offs.

## Checks and limitations

This package includes a separate smoke checker, not the instructor's original 55-check grader. `run.sh check` uses the original `checks/Check.java` if you add it; otherwise it uses `checks/SmokeCheck.java`. All source compiles with Java 21, but runtime Redis verification requires a Redis server and must be done locally. Do not run tests against a production Redis instance.

The intentionally naive flash-sale method is retained for comparison. The app is a local lab: OTP values are printed/returned for demonstration, Pub/Sub is not durable, FakeDb is process-local, and the checkout/worker flow does not guarantee exactly-once processing. See the design answers for production improvements.
