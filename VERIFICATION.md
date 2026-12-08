# Verification report — updated implementation

## Original Assignment 1 instructor checks

Executed on Java 21 against the formatted solution servers; each checker was run with its server(s) on the original lab ports. The original drivers were restored unchanged (Git blob hash verified).

| Exercise | Passed | Failed | Original Check.java Git blob SHA |
|---|---:|---:|---|
| 01 REST | 21 | 0 | `47953ea0fe05aa7c6194f2d0c4d74bcfe793e0f0` |
| 02 Polling | 7 | 0 | `f70b12ebccbc929342b76e06a788fd3b0e5d80a4` |
| 03 SSE | 7 | 0 | `b0eda09f897e85c0fc538d4a0f8a67bb9a71128b` |
| 04 WebSocket | 11 | 0 | `6f72b4e95087ceac35293742602db18db9811c75` |
| 05 Webhooks | 11 | 0 | `b880f7979d2e8b54ab28029582cbc47d6653b2e8` |
| **Total** | **57** | **0** | |

[Actual checker console output](verification/assignment1-checks.txt) is included. Timing-sensitive tests can vary with load; these are results of the local runs, not a guarantee for every machine.

## Other verification

- Java 21 compile: all plain-Java servers, PollingClient, ChatClient, standalone GraphQL Check, Redis feature classes, App, KitchenWorker and SmokeCheck — passed.
- GraphQL/gRPC servers and gRPC integration checker: Maven unavailable; compilation/runtime verification not performed. New GraphQL standalone driver compiles; its network assertions have not been executed.
- Assignment 2: Java compilation passed. Redis runtime not executed (Redis unavailable); independent `SmokeCheck.java` retained. Original separate 55-case Redis grader is not included.
- Assignment 1 code was reformatted with explanatory comments; REST/SSE/etc. retain simplified browser demos from the earlier reference package. Lua formatting was also improved; Redis runtime is still unverified.
- Optional stretch goals are selective. Experiment results require your own measurements and group PR review history must be genuine. This is an educational reference implementation, not a production-ready system.
