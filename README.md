# QuickBite — HLD Assignment Solutions

Completed reference implementations for the [HLD_Assignments_Weekend](https://github.com/pradeepchaudhary99/HLD_Assignments_Weekend) exercises. The source files are already populated with solutions. No patch or Python setup script is required.

## Contents

- [Assignment 1 — API Design Lab](Assignment-1/README.md): REST, polling, SSE, WebSocket, webhooks, GraphQL, gRPC, and the capstone design. [Written answers](Assignment-1/ANSWERS.md).
- [Assignment 2 — Redis Group Assignment](Assignment-2/redis-group-assignment/README.md): all ten features, checkout and kitchen worker, key registry, and design answers.

## Requirements

Java 21+, Maven for GraphQL/gRPC, and Redis 7 (Docker Compose or a local instance) for Assignment 2. Start exercises from their own directories; do not compile the independent Assignment 1 programs together because they each contain their own helper classes.

## Updated edition — runnable drivers and code explanations

- Exercises 01–05 contain the original instructor `Check.java` files, restored byte-for-byte and checked against their Git blob hashes.
- Exercise 06 includes a new JDK HTTP `Check.java` for GraphQL. Exercise 07 includes the existing `DeliveryClient.java` demo and a new Maven `lab.Check` integration driver. Exercise 08 is a written capstone and has no driver by design.
- Each coding exercise has `IMPLEMENTATION.md` with method explanations, reasons for the design, diagrams, failure modes and hands-on practice. Java solution files have readable blocks and explanatory method comments; the schema, protobuf and Maven descriptors are formatted. Assignment 2 includes [a full Redis implementation walkthrough](Assignment-2/redis-group-assignment/docs/IMPLEMENTATION.md).

## Verification

All **57 original instructor checks across Assignment 1 exercises 01–05 passed** on Java 21 after formatting (REST 21, polling 7, SSE 7, WebSocket 11, webhook 11). The console clients, standalone GraphQL driver and Redis source/smoke checker also compile. See [VERIFICATION.md](VERIFICATION.md) and the raw [checker results](verification/assignment1-checks.txt). GraphQL and gRPC server builds and Redis runtime checks still require Maven and Redis, which were unavailable here. Assignment 2 retains its independent smoke checker, not the instructor's separate group grader. Browser demos and supporting code are simplified reference implementations, not verbatim copies of the starter repository.

## Uploading to GitHub

Create a new repository, unzip this archive, and upload the contents of this directory (including `Assignment-1` and `Assignment-2`). Or copy the completed source into your existing assignment repository while retaining its original checkers and instructions. If using Git locally:

```bash
git init
git add .
git commit -m "Complete QuickBite HLD assignments"
git branch -M main
git remote add origin https://github.com/YOUR-USERNAME/YOUR-REPOSITORY.git
git push -u origin main
```

Use a new empty remote for these commands. For an existing repository, commit changes on an appropriate branch instead. No repository was modified by preparing this archive. Credit the original assignment repository and follow your instructor's collaboration/submission rules; group PR history and actual measured experiments must be completed by the team.
