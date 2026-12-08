# Assignment 1 — QuickBite API design lab

Complete reference solutions for seven coding exercises and a written capstone. Java 21+ is required. Exercises 01–05 run with the JDK alone; Maven is required for 06–07. Run each exercise in its own directory, not all Java files in a shared compilation because the labs use independent helper classes.

## Run the servers and drivers

Start the server first, keep it running, then open a new terminal in the same exercise directory for the driver. Stop servers with Ctrl+C. Exercise 05 requires two server terminals (normal mode for the original checker).

| Exercise | Server command | Driver/checker command | Study guide |
|---|---|---|---|
| 01 REST (8081) | `java OrderApi.java` | `java Check.java` | [Implementation](01-rest/IMPLEMENTATION.md) |
| 02 Polling (8082) | `java TrackingServer.java` | `java Check.java`; `java PollingClient.java short 2000`; `java PollingClient.java long` | [Implementation](02-polling/IMPLEMENTATION.md) |
| 03 SSE (8083) | `java SseServer.java` | `java Check.java` | [Implementation](03-sse/IMPLEMENTATION.md) |
| 04 WebSockets (8084) | `java ChatServer.java` | `java Check.java`; `java ChatClient.java ord_42 Ravi` | [Implementation](04-websockets/IMPLEMENTATION.md) |
| 05 Webhooks (8091/8092) | `java PayGateway.java` and `java MerchantApp.java` | `java Check.java` (also uses port 8093) | [Implementation](05-webhooks/IMPLEMENTATION.md) |
| 06 GraphQL (8086) | `mvn -q compile exec:java` | `java Check.java` (new HTTP driver) | [Implementation](06-graphql/IMPLEMENTATION.md) |
| 07 gRPC (9090) | `mvn -q compile exec:java` | `mvn -q compile exec:java -Dexec.mainClass=lab.DeliveryClient`; `mvn -q compile exec:java -Dexec.mainClass=lab.Check` (new integration driver) | [Implementation](07-grpc/IMPLEMENTATION.md) |
| 08 Capstone | No server | No Java driver; written design exercise | [Solution](08-capstone/README.md) |

The original `Check.java` files for exercises 01–05 are unchanged from the instructor's repository. All 57 checks passed locally on Java 21. The 06/07 drivers are supplemental because the original exercises did not include automatic checkers. Their runtime behavior still needs Maven dependencies.

Read [ANSWERS.md](ANSWERS.md) for the written questions, query examples and capstone design. Read each `IMPLEMENTATION.md` before attempting the code independently. The root `smoke_test.py` provides additional lightweight checks.
