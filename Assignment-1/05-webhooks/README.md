# 05 — Webhooks

Start `java PayGateway.java` and `java MerchantApp.java` in separate terminals. Use `--duplicate` on the gateway and `--flaky` on the merchant to demonstrate duplicate and failed deliveries.

```bash
curl -s -X POST localhost:8092/orders -d '{"amount":499}'
curl -s localhost:8092/orders/ord_701
curl -s localhost:8092/stats
curl -s localhost:8091/deliveries
```

The gateway signs every attempt with HMAC-SHA256; the merchant verifies timestamp and signature, deduplicates events and updates the order. The secret is deliberately a local demonstration value. In production use secret management, endpoint allowlisting, TLS, durable event storage and reconciliation. See `../ANSWERS.md`.

## Driver / verification

Keep the server(s) running in separate terminal(s), then open another terminal in this folder:

```bash
java Check.java
```

This is the instructor's original `Check.java`, restored unchanged. Start both servers **without** chaos flags for the checker; port 8093 must also be free. 

## Study guide

Read [IMPLEMENTATION.md](IMPLEMENTATION.md) for method-by-method code flow, design rationale, failure cases, diagrams and independent practice.
