# 07 — gRPC

Requires Java 21 and Maven. In this directory:

```bash
mvn compile exec:java
```

In a second terminal:

```bash
mvn compile exec:java -Dexec.mainClass=lab.DeliveryClient
```

The protobuf contract generates Java stubs. The solution implements unary ETA lookup, server-streamed locations, client-streamed route aggregation, deadlines and gRPC error codes. See `../ANSWERS.md`.

## Driver / verification

After starting the server, run the demonstration `DeliveryClient` above, or run the new assertion driver:

```bash
mvn -q compile exec:java -Dexec.mainClass=lab.Check
```

The original lab provided `DeliveryClient.java` rather than a separate checker.

## Study guide

Read [IMPLEMENTATION.md](IMPLEMENTATION.md) for method-by-method code flow, design rationale, failure cases, diagrams and independent practice.
