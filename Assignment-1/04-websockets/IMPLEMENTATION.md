# WebSockets — Chat — Implementation explained

## Purpose and file roles

`ChatServer.java` accepts raw TCP sockets, performs the HTTP upgrade and handles frames and rooms. `ChatClient.java` is the interactive console driver using the JDK WebSocket client. `Check.java` is the **original instructor driver** and connects multiple real WebSocket peers.

```mermaid
sequenceDiagram
    participant A as Alice
    participant S as ChatServer
    participant B as Bob
    A->>S: HTTP Upgrade + Sec-WebSocket-Key
    S-->>A: 101 + computed Sec-WebSocket-Accept
    B->>S: Upgrade into same room
    S-->>A: Bob joined
    A->>S: Text frame
    S-->>B: Message from Alice
    S-->>A: Message echo
```

## Implementation walkthrough

| Method or class | What it does | Why |
|---|---|---|
| `main` / `handle` | Accepts sockets; parses the opening HTTP request; serves browser page or upgrades. | WebSocket begins as HTTP and switches protocol on the same TCP connection; virtual threads handle blocking I/O. |
| `acceptKey` | SHA-1 of client key plus the fixed WebSocket GUID, Base64 encoded. | This is the RFC 6455 handshake proof. It is not identity authentication. |
| `Ws.readFrame` | Reads header, length, optional mask, payload and text fragments. | TCP is a byte stream, so frame boundaries must be decoded explicitly. Browser frames are masked. |
| `Ws.writeFrame` | Writes FIN/opcode, payload length and unmasked server bytes. | The client needs well-formed frames, not ordinary HTTP responses. |
| `Client.send` | Synchronizes writes per peer. | Two broadcasters cannot interleave bytes on the same socket. |
| `onOpen` | Adds the client to a concurrent room membership set, emits system notification and online list. | Rooms isolate orders; membership operations may occur concurrently. |
| `onMessage` | Parses JSON; broadcasts normal messages including sender; sends typing only to peers; ignores blank messages. | Normal echo is a simple application-level receipt; typing is ephemeral and sender does not need it. |
| `onClose` | Removes peer and empty room; broadcasts leave. | Avoids stale membership and memory leaks. |
| `ChatClient` | Opens via `HttpClient.newWebSocketBuilder`, handles listener demand and console input. | Uses a compliant JDK client, demonstrating full-duplex messages without manual frame encoding. |

## Practice independently

Open two tabs in the same room, send a message and observe both receive it. Open a third tab in a different room and verify isolation. Try a typing event, unknown message type and `/quit`. Run `java Check.java` (11 cases) after the server is started.

A room map belongs to one JVM. Across multiple servers use a shared message bus (e.g., Redis Pub/Sub) to fan out events, plus durable messages if needed. Sticky sessions alone do not ensure different participants connect to the same server. This lab is not a full RFC 6455 production implementation: authorization, origin/TLS handling, frame validation, heartbeats and slow-client protection require additional work.
