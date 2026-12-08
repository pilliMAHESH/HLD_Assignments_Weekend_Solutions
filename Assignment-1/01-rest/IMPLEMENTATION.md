# REST — Order API — Implementation explained

## Purpose and file roles

`OrderApi.java` contains the HTTP server, domain records, routing, business methods and minimal `Http` / `Json` helpers. `Check.java` is the **original instructor driver**; it sends requests to the running server and verifies externally visible behavior.

```mermaid
flowchart LR
    C[Client or Check.java] -->|HTTP method + resource path| R[OrderApi.orders]
    R --> V[Validate input and business rules]
    V --> S[(Orders and idempotency maps)]
    S --> H[HTTP response + JSON]
```

## Implementation walkthrough

| Method or class | What the code does | Why it is implemented this way |
|---|---|---|
| `main` | Registers `/menu`, `/orders`, `/admin/orders` and a virtual-thread executor. | Reveals how an HTTP server routes work before Spring MVC abstracts it away. |
| `Status`, `MenuItem`, `Item`, `Order` | Models domain values; `withStatus` returns a replacement record. | Immutable record components simplify snapshots and prevent accidental in-place status mutation. `List.copyOf` protects the order lines. |
| `menu` / `orders` | Selects handlers by verb and path, rejects unsupported verbs. | REST models resources; `405` plus `Allow` is more informative than a generic error. |
| `createOrder` | Parses the JSON, validates customer and quantity (1–20), calculates total from MENU and generates `ord_...`. | Never trust client-provided prices. The server enforces its own business rules. |
| `createOrder` replay | Checks the `Idempotency-Key` and writes the new order and key inside one synchronized section. | A concurrent map alone does not protect the combined check-then-create operation. A retry should not create a duplicate order. |
| `getOrder` | Returns 200 with an existing order or 404. | Missing resources are not successful reads. |
| `listOrders` | Validates optional status and pagination, snapshots the filtered map, then uses `skip`/`limit`. | The total counts all matching records before pagination; a consistent snapshot avoids iterator races. Limit 1–50 prevents oversized pages. |
| `patchOrder` | Allows only `CANCELLED` from `PLACED`; updates inside the same lock. | The check and transition must not race with kitchen updates. Invalid status is 400; valid request conflicting with current state is 409. |
| `adminAdvance` | Simulates kitchen transitions while preserving cancelled orders. | Allows the driver to test cancellation conflicts without a second real service. |
| `Http.safe`, `Json` | Maps bad input to 400 and unexpected bugs to 500; serializes records and parses JSON. | Keeps protocol handling separate from business logic and closes resources in `finally`. |

## Example trace

`POST /orders` with 2 dosas (129 each) and 1 gulab jamun (79) produces `total=337`, `status=PLACED`, HTTP 201 and `Location: /orders/ord_...`. Sending the same idempotency key again returns the existing ID, HTTP 200 and `Idempotent-Replayed: true`.

The first request is not inherently idempotent because it creates a new resource. The key makes a particular retry safe. In this lab the keys are global and in-memory; a production design needs a customer-scoped unique key, stored payload fingerprint, expiry policy, durable order storage and a database transaction. Offset pagination may skip or repeat results under concurrent inserts; prefer cursor pagination at scale.

## Practice independently

1. Implement the domain records and the menu endpoint, then create orders with validation.
2. Implement lookup, filtering and pagination; try invalid status and limit 500.
3. Implement cancellation, then use the admin endpoint before attempting to cancel.
4. Implement idempotency last. Send concurrent requests sharing the same key and verify one order ID.
5. Start the server and run `java Check.java`. The restored driver checks 21 cases.
