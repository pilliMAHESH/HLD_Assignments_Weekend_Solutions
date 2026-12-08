# 01 — REST API

`java OrderApi.java` (port 8081). Implements menu retrieval, validated order creation, order lookup, filtered offset pagination, cancellation and atomic idempotency-key replay.

```bash
curl -i localhost:8081/menu
curl -i -X POST localhost:8081/orders -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-1' -d '{"customerId":"cust_7","items":[{"itemId":"masala-dosa","qty":2}]}'
curl -i 'localhost:8081/orders?status=PLACED&limit=10&offset=0'
curl -i -X PATCH localhost:8081/orders/ord_1001 -d '{"status":"CANCELLED"}'
```

Repeat the POST with the same key: the first response is 201 and the replay is 200. Cancelled orders remain in history. See the written solutions in `../ANSWERS.md`.

## Driver / verification

Keep the server(s) running in separate terminal(s), then open another terminal in this folder:

```bash
java Check.java
```

This is the instructor's original `Check.java`, restored unchanged. 

## Study guide

Read [IMPLEMENTATION.md](IMPLEMENTATION.md) for method-by-method code flow, design rationale, failure cases, diagrams and independent practice.
