# SSE — Stream and replay — Implementation explained

## Purpose and file roles

`SseServer.java` contains the simulated kitchen, per-order event history, event-stream writer and browser tracker. `Check.java` is the **original instructor driver** and parses the actual event stream.

```mermaid
sequenceDiagram
    participant C as Browser / Check
    participant S as SSE server
    C->>S: GET /orders/id/events
    S-->>C: 200 text/event-stream; id 1
    S-->>C: id 2
    Note over C: Connection interrupted
    C->>S: Last-Event-ID: 2
    S-->>C: Replay id 3, 4, 5; close
    C->>S: Last-Event-ID: 5
    S-->>C: 204 stop reconnecting
```

## Implementation walkthrough

| Method | What it does | Why |
|---|---|---|
| `TrackedOrder.record` | Appends a map containing ID, status, version and changedAt. | History preserves intermediate events rather than only the newest snapshot. Version serves as event ID. |
| `advance` / `scheduleNextStep` | Adds the next state while locked and signals waiters. | Prevents inconsistent history and wakes all connected streams. |
| `writeEvent` | Writes `id:`, `event:` and `data:` lines followed by an empty line; flushes. | This is the SSE wire format. Without flush, events can be buffered until the stream closes. |
| `stream` cursor | Reads `Last-Event-ID`, falling back to `lastEventId` query parameter; validates nonnegative number. | Supports automatic EventSource reconnects and explicit new connections. |
| `stream` completed check | If all final events were already received, returns HTTP 204. | A browser should stop retrying a completed order. |
| `stream` wait and replay | Sends streaming headers; waits under the order lock; copies unseen entries; writes outside the lock. | Protects the list without letting slow network clients block kitchen updates. |
| `stream` idle/close | Sends `: keep-alive` after idle wait, closes after DELIVERED or disconnect. | Prevents some proxy idle timeouts and releases connection resources. |
| `TrackerPage` | Uses `EventSource` and remembers the last ID. | A browser parses SSE natively and can resume after interruption. |

Example frame: `id: 3
event: status
data: {"status":"PREPARING"}

` (newlines are literal on the wire). The response uses `sendResponseHeaders(200, 0)` for chunked streaming.

## Practice independently

Create one order, inspect raw events using `curl -N`, then reconnect with `Last-Event-ID: 3`. Expect only 4 and 5. Reconnect after 5 and expect 204. Run `java Check.java` while the server is active (7 cases, including live arrival timing).

SSE is a one-way server stream; clients send commands through ordinary HTTP. In production persist events (e.g., Redis Streams or Kafka) and authorize access to each order, set proxy buffering/timeout policy and bound per-connection buffers. The lab's in-memory history disappears on restart.
