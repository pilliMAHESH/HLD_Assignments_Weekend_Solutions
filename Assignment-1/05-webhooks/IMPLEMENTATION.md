# Webhooks — Payment callbacks — Implementation explained

## Purpose and file roles

`PayGateway.java` simulates QuickPay and sends callbacks. `MerchantApp.java` creates orders and receives callbacks. `Check.java` is the **original instructor driver**: it launches a temporary flaky callback receiver on port 8093, checks delivery backoff, then exercises the merchant's real endpoint. No external payment service is contacted.

```mermaid
sequenceDiagram
    participant M as MerchantApp
    participant P as PayGateway
    M->>P: POST /payments
    P-->>M: 202 PENDING
    Note over P: Bank simulation
    P->>M: Signed event evt_1
    M-->>P: 503 simulated failure
    P->>M: Same event ID + fresh signature
    M-->>P: 200 processed
```

## Implementation walkthrough

| Method | What it does | Why |
|---|---|---|
| `MerchantApp.createOrder` | Validates amount, creates pending order, calls gateway and returns 201. | Order creation and eventual payment completion are different operations. |
| `PayGateway.createPayment` | Creates payment and schedules settlement after ~1.5 s, returns 202. | The bank may be slow; accept work without blocking the original request. |
| `settle` | Determines simulated outcome and creates a stable event ID. Starts delivery on virtual threads. | Retries and duplicates must refer to the same event to allow deduplication. |
| `signatureHeader` / `hmacHex` | Signs `unixSeconds + "." + rawBody` with HMAC-SHA256. | Proves shared-secret possession and payload integrity, including timestamp. |
| `deliverWithRetries` | Sends POST with fresh signature and five-second timeout, records attempt, stops at 2xx or retries after 1/2/4/8 s. | Handles temporary failures without tight retry loops. Same payload and event ID are retained. |
| `receiveWebhook` signature | Reads raw body, parses `t`/`v1`, rejects timestamps outside ±300 s, compares MAC using `MessageDigest.isEqual`. | Re-serialization can change bytes; signature must be checked before applying data. Signed time limits old replays. |
| `receiveWebhook` dedup | Atomically adds event ID to a concurrent set; duplicate returns 200. | Gateway delivery is at least once. The duplicate needs an acknowledgement, not another retry. |
| `receiveWebhook` apply | Updates order to PAID or PAYMENT_FAILED and does not downgrade a PAID order on late failure. | Business state transitions must account for reordered events. Unknown orders receive 200 in the lab. |
| `/stats`, `/deliveries` | Expose counters and attempt history. | Make duplicates and failure recovery observable. |

## Practice independently

Start both servers in normal mode for `java Check.java` (11 cases). Restart with gateway `--duplicate` and merchant `--flaky` to see retries and duplicate acknowledgements. Place a payment of 499 and one of 20000, then inspect orders and `/stats`. Change a signed payload locally in a test and verify a 401 response.

The demonstration secret is not a real credential. Production systems require TLS, approved callback URLs, durable deduplication and business updates in one transaction, payment reconciliation, secrets management and a retry policy with jitter. The in-memory set does not guarantee exactly-once processing across restarts.
