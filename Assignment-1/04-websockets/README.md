# 04 — WebSocket chat

Run `java ChatServer.java` and open http://localhost:8084 in two tabs, joining the same order under different usernames. Or run `java ChatClient.java ord_42 Ravi` and `java ChatClient.java ord_42 Asha` in separate terminals. Type `/quit` to disconnect. The server implements the upgrade handshake, text framing, room broadcasts, typing indicators and leave events. This is a learning implementation, not a complete production RFC 6455 server. See `../ANSWERS.md`.

## Driver / verification

Keep the server(s) running in separate terminal(s), then open another terminal in this folder:

```bash
java Check.java
```

This is the instructor's original `Check.java`, restored unchanged. `ChatClient.java` also provides a manual chat driver. 

## Study guide

Read [IMPLEMENTATION.md](IMPLEMENTATION.md) for method-by-method code flow, design rationale, failure cases, diagrams and independent practice.
