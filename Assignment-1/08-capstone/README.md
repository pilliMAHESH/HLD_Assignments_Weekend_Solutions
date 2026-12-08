# Exercise 08 — Capstone solution

This is the original written system-design exercise, not a coding lab. No Java driver is required. To practice, cover the solution tables and draw the architecture independently, label each arrow with the selected protocol, and explain one scaling/failure trade-off per arrow.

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
