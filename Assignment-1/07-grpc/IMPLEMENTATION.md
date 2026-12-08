# gRPC — Contract-first RPC — Implementation explained

## Purpose and file roles

`delivery.proto` is the API contract; Maven generates message types and service stubs. `DeliveryServer.java` implements RPCs. `DeliveryClient.java` is the original-style demonstration driver and prints ETA, payload sizes, streaming positions and route summary. `src/main/java/lab/Check.java` is a **new assertion-based gRPC integration driver**.

```mermaid
flowchart LR
    P[delivery.proto] -->|protoc| G[Messages and generated stubs]
    G --> C[DeliveryClient / Check]
    G --> S[DeliveryServer implementation]
    C <-->|HTTP/2 + protobuf| S
```

## Implementation walkthrough

| Method or contract | What it does | Why |
|---|---|---|
| `delivery.proto` | Defines unary `GetEta`, server-streaming `TrackRider`, client-streaming `UploadRoute`. | Typed contract and field numbers allow generated Java code and compatible schema evolution. |
| `DeliveryServer.main` | Registers service implementation on 9090 and awaits termination. | gRPC library owns HTTP/2 transport and dispatch. |
| `getEta` | Looks up trip, returns NOT_FOUND or calculates ceiling of meters / 250. | Unary RPC sends one reply and completes; 2400m gives 10 minutes. |
| `trackRider` | Sends six position snapshots ~500 ms apart, distance decreases to zero, exits on cancellation. | Server streaming delivers incremental updates without a request for every position. Check cancellation to avoid waste. |
| `uploadRoute` | Returns an observer with previous point, point count and accumulated haversine distance. | Client streaming sends many records but one aggregate reply; state belongs to one call. |
| `DeliveryClient.unary` | Uses blocking stub with two-second deadline, shows protobuf and JSON payload sizes, handles missing order. | Deadline bounds work and prevents indefinite waiting. Payload size comparison excludes HTTP/2 framing. |
| `DeliveryClient.streaming` | Iterates stream, deliberately sets short deadline for second order. | Shows real cancellation/failure when latency budget expires. |
| `DeliveryClient.clientStreaming` | Uses async stub and waits for callback with CountDownLatch. | Blocking unary stubs cannot represent asynchronous client-stream uploads. |
| `Check` | Verifies ETA, NOT_FOUND, six monotonic updates, deadline and aggregated route. | Demonstrates a driver that asserts actual service behavior rather than only printing output. |

## Practice independently

Terminal 1: `mvn -q compile exec:java`. Terminal 2: `mvn -q compile exec:java -Dexec.mainClass=lab.DeliveryClient`. Then run `mvn -q compile exec:java -Dexec.mainClass=lab.Check` for five additional checks. Generated sources appear under Maven's `target/generated-sources` and should not be committed.

Add a new protobuf field with a previously unused field number and explain how old clients handle it. Never renumber an existing field. Production systems need TLS, authentication, deadline propagation, cancellation, health checks, load balancing, backpressure and observability. This local demo uses plaintext. Maven runtime checks remain unverified here.
