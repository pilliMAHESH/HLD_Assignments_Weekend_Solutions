# Assignment 1 — API Design Lab: written solutions

## 01 — REST

| User action | Method | Path | Success | Failure |
|---|---|---|---|---|
| See menu | GET | /menu | 200 | 405 |
| Place order | POST | /orders | 201 + Location; 200 replay | 400 |
| View order | GET | /orders/{id} | 200 | 404 |
| List orders | GET | /orders?limit=10&offset=0&status=PLACED | 200 | 400 |
| Cancel order | PATCH | /orders/{id} | 200 | 400, 404, 409 |

1. 400 means malformed or invalid request (bad quantity); 404 means resource absent; 409 means conflict with current state (already preparing); 422 means syntactically valid content that cannot be processed semantically. This lab uses 400 for validation rather than 422.
2. Idempotency means repeating the same request has the same intended effect, not necessarily the same status code. GET/PUT/DELETE are defined as idempotent; POST can create duplicates, so retry with a stable idempotency key. The server must atomically store the key and order.
3. Preserve orders for audit, receipts, customer support and refunds; cancellation changes business state rather than deleting history.
4. PATCH models changing status on a resource; POST /orders/{id}/cancel expresses an explicit business command with separate authorization and side effects. Both must enforce valid transitions.
5. Use an opaque cursor encoding the last (createdAt,id) pair, deterministic ordering and a WHERE tuple comparison; return nextCursor. This avoids offset shifts on inserts, though changed/deleted records still require care.
6. Use /v1/orders: visible, easy to route, log and document. Maintain backward-compatible changes within a version; use a new version for breaking changes.

## 02 — Polling

| Mode | Requests | Wasted | Average notice delay | Missed steps |
|---|---|---|---|---|
| Short 500 ms | measure | measure | ~250 ms theoretical | measure |
| Short 2000 ms | measure | measure | ~1000 ms theoretical | measure |
| Short 5000 ms | measure | measure | ~2500 ms theoretical | measure |
| Long | measure (ideal 5 status responses) | measure | near network/processing latency | measure |

Delay estimates assume random independent timing and ignore latency. Kitchen timing is randomized; use real scorecards, not invented results.

1. Short intervals improve freshness and increase request volume, battery use and server work; longer intervals reduce overhead but may miss intermediate states.
2. 1,000,000 / 2 = 500,000 requests/s. Wasted fraction depends on change frequency; if no status changes, all are wasted. With one status change per 3 s and ideal observations, about 166,667/s are wasted (one-third), but randomized timing and skipped updates change that estimate.
3. Virtual threads park cheaply while waiting; a fixed pool of 8 can have all workers blocked, delaying the ninth request and other requests. CPU, sockets and memory still matter.
4. signalAll wakes all clients waiting on the same changed order; signal wakes only one. Use a while loop for spurious wakeups and version checks.
5. sinceVersion makes the request stateless across API replicas, avoiding per-client state and sticky sessions. Order state itself still must be shared.
6. A bounded 25-second wait returns 204 before a typical 60-second proxy idle cutoff. Reconnect immediately after 204; retry network failures with backoff.
7. A 10-minute report job can be polled every 10–30 seconds; no need for a permanent socket when seconds don't matter.

## 03 — SSE

1. In the ideal five-state tracker, long polling uses five status requests; SSE uses one request carrying five events. Both keep connections waiting, but SSE avoids repeated HTTP requests and supports ordered replay.
2. Last-Event-ID identifies the last received event, so a history is needed to replay later events. A durable Redis Stream or Kafka log plus cursor mapping supports multi-instance replay.
3. Comment lines do not dispatch application events. They keep connections active through proxy/load balancer idle timeouts and help detect broken connections.
4. SSE is downstream only; client uses separate HTTP POST/PATCH requests. Fine for order tracking; bidirectional chat may be easier with WebSocket.
5. A seventh HTTP/1.1 tab may wait for a connection, depending on browser policy. HTTP/2 multiplexes streams within one connection, subject to negotiated stream limits.
6. AI token streaming and live sports scoreboards are good fits because updates are primarily server-to-browser.

## 04 — WebSockets

1. HTTP Upgrade uses existing HTTP routing and infrastructure, then switches the same connection to full-duplex frames. In production use wss:// and TLS.
2. Client masking makes attacker-selected bytes less predictable on the wire, reducing cross-protocol proxy cache poisoning; it is not encryption.
3. Each instance sees only local clients. Publish room messages to shared Redis Pub/Sub; every instance forwards to local room members. Kafka can provide durable history with appropriate routing. Sticky sessions keep a client on one node, but do not ensure both chat participants are on the same node.
4. As an illustrative capacity estimate, 100k connections x 32 KB = 3.2 GB just for connection memory; real limits include TLS buffers, file descriptors, kernel TCP memory, network throughput and backpressure. Measure with load tests.
5. Server pings periodically, expects pong, times out stale clients, closes sockets and removes room membership. A missing close frame cannot be relied on.
6. POST + SSE is simpler where outgoing messages are infrequent, HTTP auth/retry semantics matter and only downstream needs streaming; WebSocket fits frequent duplex messages and typing indicators.

## 05 — Webhooks

1. Push avoids polling and delivers asynchronous results quickly. Polling remains a reconciliation fallback when retries fail, during outages, or when the merchant suspects missing events.
2. HMAC authenticates both sender (shared secret) and message integrity. A static token only authenticates possession and does not bind timestamp/body.
3. Signed timestamp plus tolerance limits replay of intercepted old requests. Duplicates inside the allowed window still need event-id deduplication.
4. Constant-time comparison avoids leaking information from early-exit comparison timing. Use MessageDigest.isEqual for the signatures.
5. JSON whitespace/key order may change during serialization. Verify the exact original payload before parsing; use raw bytes in production.
6. 200 acknowledges successful prior processing; 409 would trigger useless retries. Deduplication and business changes should commit together durably.
7. Eight seconds exceeds a five-second gateway timeout, causing retries and potentially duplicate work. Persist/queue the validated event, acknowledge quickly, send email asynchronously.
8. A late failure should not overwrite a confirmed success unless a separate valid reversal/refund event occurs. Enforce a monotonic state machine, payment identifiers and versions; reconcile ambiguity with gateway.

## 06 — GraphQL

Run these queries in the playground. Variables are supplied separately as JSON.

```graphql
query All { restaurants { name deliveryMinutes } }
query ById($id: ID!) { restaurant(id: $id) { name menu { id name price veg bestseller } } }
query Home { restaurants(cuisine: "South Indian") { name rating menu(vegOnly: true) { name price } } }
query Aliases { dosa: restaurant(id:"r1") { name rating } idli: restaurant(id:"r4") { name rating } }
fragment CardFields on Restaurant { name rating deliveryMinutes }
query Cards { dosa: restaurant(id:"r1") { ...CardFields } idli: restaurant(id:"r4") { ...CardFields } }
mutation BadReview { addReview(input:{restaurantId:"r1",rating:7,comment:"test"}) { id rating } }
query BadField { restaurants { owner } }
query Introspection { __schema { queryType { name } types { name } } }
```
ById variables: `{"id":"r2"}`. Home returns Dosa Junction and Idli Express, with 3 and 2 veg dishes respectively (the schema has no limit argument, despite the story saying two dishes). One GraphQL request versus three REST requests for the equivalent filtered home screen (or six if fetching every menu). Measure actual bytes using curl/wc; do not claim measured values. The invalid rating returns HTTP 200 with `errors` in this lab, and the nonexistent owner field is rejected at validation before resolvers. Introspection powers schema-aware editors and client generation.

1. One restaurant query + N menu queries; 1000 restaurants can cause 1001 DB queries. A request-scoped DataLoader batches IDs into one DB query, then maps results back; use filtering and pagination as well.
2. GraphQL supports partial data with field-level errors. Monitor `errors`, resolver latency and error paths in addition to HTTP status.
3. Cache persisted query IDs with variables and user context, GET for safe persisted reads, normalized client cache, and resolver-level caching. Never share private results across users.
4. Enforce depth, cost and field/alias limits, pagination, timeouts, rate limits and authorization per resolver.
5. Public third-party API: REST (simple HTTP semantics); internal mobile BFF: GraphQL (client-selected shape); service-to-service: gRPC (typed efficient contract). Trade-offs depend on workload and client support.

## 07 — gRPC

1. Protobuf sends numeric field tags and compact varints instead of field names and JSON punctuation. Payload size comparison excludes transport headers; measure actual output.
2. Old clients ignore unknown field 4 (often preserving it on reserialization). Renumbering minutes breaks compatibility: old clients read field 2 as absent. Never reuse field numbers; reserve removed fields.
3. Browsers cannot expose all native gRPC HTTP/2 framing/trailer behavior through standard browser APIs. gRPC-Web uses a compatible protocol and proxy; a REST/JSON gateway is another option.
4. Deadlines bound resource consumption and latency. Propagate remaining budget downstream, cancel work when expired, and retry only safe operations within the deadline.
5. NOT_FOUND→404; INVALID_ARGUMENT→400; UNAUTHENTICATED→401; PERMISSION_DENIED→403; UNAVAILABLE→503; DEADLINE_EXCEEDED→504. Approximate application mappings, not actual gRPC HTTP status lines.
6. L4 balances TCP connections rather than each multiplexed RPC; long-lived connections may overload one backend. Use gRPC-aware L7 balancing or client-side round robin and service discovery.
7. Choose gRPC for controlled internal clients, strong contracts, high throughput and streaming; REST is simpler for broad public/browser clients, HTTP caching and human-readable debugging.

## 08 — Capstone

### A. Comparison

| Criterion | REST | Short poll | Long poll | SSE | WebSocket | Webhook | GraphQL | gRPC |
|---|---|---|---|---|---|---|---|---|
| Initiator | Client | Client timer | Client | Client opens | Client opens | Event producer | Client | Client |
| Data flow | Request/reply | Request/reply | Delayed reply | Server push | Duplex | Producer→receiver POST + ack | Request/reply; subscriptions extra | Unary or streams |
| Connection | Reused HTTP, separate requests | Repeated requests | One outstanding request, re-open | Held response | Held duplex socket | Per callback request, may reuse TCP | Usually HTTP request | Multiplexed channel |
| Format | Often JSON | Often JSON | Often JSON | UTF-8 text/event-stream | Text/binary frames | Often JSON | GraphQL + JSON | Protobuf |
| Browser native | Yes | Yes | Yes | Yes | Yes | Receiver typically server | Yes over HTTP | gRPC-Web/proxy needed |
| Scaling concern | DB/QPS | Wasted QPS | Open requests | Fanout/replay | Connections/room routing | Retry storms | N+1/cost | L7 load balancing/deadlines |
| Example | GitHub REST API | Poll CI status API | Amazon SQS long polling | AI token streams | Collaborative chat | Stripe events | GitHub GraphQL | Kubernetes etcd client RPC |

### B. Scenarios

| # | Choice and reason | One failure mode |
|---|---|---|
| 1 | SSE: infrequent one-way order updates | Disconnect loses events without replay |
| 2 | SSE: read-only quotes, batch updates | Slow consumer/backpressure |
| 3 | WebSocket: instant bidirectional quiz | Reconnect duplicates answers |
| 4 | Webhook: asynchronous server notification days later | Endpoint unavailable; retry/reconcile |
| 5 | POST job + short polling: infrequent completion checks | Excessive polling or job failure |
| 6 | gRPC unary: typed low-latency internal call | Deadline exhaustion |
| 7 | GraphQL: client-specific fields | Expensive nested requests |
| 8 | REST: standard partner CRUD | Duplicate mutations or bad versions |
| 9 | SSE: one-way incremental tokens | Proxy buffering/disconnect |
| 10 | WebSocket: duplex collaboration | Concurrent edits conflict; CRDT/OT needed |
| 11 | Webhook: CI sends event to Slack | Duplicate notifications |
| 12 | WebSocket: repeated GPS upload while connected | Mobile network drops; buffer/reconnect |
| 13 | Short polling: CLI can wait and back off | Rate limit or infinite wait |
| 14 | Long polling: return within 20–25 seconds, reissue | Proxy closes early; retry with jitter |

### C. QuickBite system design

```mermaid
flowchart LR
 C[Customer app] -->|GraphQL browse| G[API gateway / BFF]
 C -->|REST place order| G
 G -->|REST or gRPC| O[Order service]
 G -->|GraphQL resolvers| M[Menu service]
 M --> DB[(Database)]
 O -->|REST charge| P[Payment gateway]
 P -->|Signed webhook result| O
 T[Restaurant tablet] -->|REST accept| G
 O -->|Webhook new order| POS[Partner POS]
 O -->|gRPC ETA| D[Delivery service]
 O -->|gRPC quote| PR[Pricing service]
 D -->|gRPC fee lookup| PR
 O -->|Publish status| E[Event bus / durable log]
 D -->|Publish GPS| E
 E --> S[SSE service]
 S -->|SSE status and live map| C
 R[Rider app] -->|WebSocket GPS| D
 R <-->|WebSocket chat| W[Chat service]
 C <-->|WebSocket chat| W
```
1. Live tracking/chat at 1M concurrent users is particularly difficult: open connections, memory, fanout, load-balancer timeouts, slow clients. Partition by order/room, use Redis Pub/Sub for live fanout and durable event log for replay, and autoscale connection gateways. At 1M simultaneous clients polling every 2s, alternative polling costs 500k requests/s.
2. Gateway/BFF between external clients and internal services: authentication, rate limiting, routing, correlation IDs, API versioning and response composition. Authorize each downstream resource; avoid concentrating all business logic in the gateway.
3. Payment webhook: network timeout leads to retry with same event ID and fresh signature; receiver validates signature and timestamp, uses durable unique event ID and order transaction, returns 2xx on duplicate, reconciles missing events.

### D. 60-second explanations

- SSE vs WebSocket: SSE is a single downstream HTTP stream with easy reconnect and event IDs. Prefer it for order trackers; duplex chat needs WebSocket.
- Why not poll? Polling is simple and valid when freshness is low priority. High-frequency polling wastes requests and still misses changes; long polling or push avoids repeated empty responses.
- Safe webhooks: verify HMAC against raw body and signed timestamp; deduplicate durably, enforce payment state transitions, acknowledge quickly, process async and reconcile missing events.
- GraphQL bad fit: simple stable resource APIs, binary bulk transfer, untrusted costly queries, or teams needing straightforward CDN caching. Use depth/cost limits when adopting it.
- gRPC internally/REST externally: gRPC provides generated contracts, compact protobuf, deadlines and multiplexing. REST offers broad client compatibility and transparent HTTP tooling. Neither is universally better.
