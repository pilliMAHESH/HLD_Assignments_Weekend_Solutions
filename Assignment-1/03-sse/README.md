# 03 — Server-sent events

Run `java SseServer.java`, then open http://localhost:8083. Place an order and simulate a network drop. The browser reconnects with its last event ID and the server replays missed events.

```bash
curl -s -X POST localhost:8083/orders -d '{"stepMs":3000}'
curl -N localhost:8083/orders/ord_101/events
curl -N -H 'Last-Event-ID: 2' localhost:8083/orders/ord_101/events
```

See `../ANSWERS.md` for the design explanations.

## Driver / verification

Keep the server(s) running in separate terminal(s), then open another terminal in this folder:

```bash
java Check.java
```

This is the instructor's original `Check.java`, restored unchanged. 

## Study guide

Read [IMPLEMENTATION.md](IMPLEMENTATION.md) for method-by-method code flow, design rationale, failure cases, diagrams and independent practice.
