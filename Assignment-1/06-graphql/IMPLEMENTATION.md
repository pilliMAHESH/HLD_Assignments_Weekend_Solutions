# GraphQL — Schema and resolvers — Implementation explained

## Purpose and file roles

`src/main/resources/schema.graphqls` describes the API. `GraphQLServer.java` contains records, mock data, resolvers, runtime wiring, HTTP adapter and playground. `pom.xml` supplies graphql-java and Jackson. `Check.java` is a **new standalone HTTP test driver** (the original lab used playground queries rather than a checker).

```mermaid
flowchart LR
    C[Client query + variables] --> E[GraphQL engine]
    S[Schema] --> E
    E --> R[Query restaurants resolver]
    R --> F[Restaurant.menu resolver per parent]
    F --> D[(Mock menu data)]
    E --> O[JSON data and errors]
```

## Implementation walkthrough

| Method | What it does | Why |
|---|---|---|
| `buildGraphQL` | Parses the SDL schema and registers field resolvers using RuntimeWiring. | Separates the API contract from the Java implementation. |
| `restaurants` | Reads optional `cuisine` argument and returns matching restaurants. | The client's arguments determine which resources are selected. |
| `restaurant` | Reads `id` and returns the matching record or null. | Schema permits a missing restaurant; a null result is valid. |
| `menu` | Gets the parent `Restaurant` via `env.getSource()`, filters vegetarian items, increments query count. | Nested resolvers execute only for selected fields; this exposes N+1 behavior. |
| `reviews` | Selects the parent's reviews, reverses order, applies `last`. | Resolves a nested collection rather than making the client fetch separately. |
| `addReview` | Validates restaurant and 1–5 rating, generates ID and appends review. | Mutations enforce business rules and return the newly stored resource. CopyOnWriteArrayList permits concurrent reads. |
| `handleGraphQL` | Parses query/variables using Jackson and executes the graph. | GraphQL error details are in the `errors` array even when this lab returns HTTP 200. |
| `handleRest` | Returns fixed REST shapes for comparison. | Demonstrates under-fetching and over-fetching without claiming GraphQL is always faster. |

For the home query with two restaurants, the client makes one GraphQL call instead of one list call plus two menu calls. However, the server still calls the menu resolver twice. In a database-backed version with N parents this can become 1+N queries. DataLoader batching should fetch all needed menus in a single `WHERE restaurant_id IN (...)` query and group them by parent.

## Practice independently

Start `mvn -q compile exec:java`, then run `java Check.java` from this folder. The new driver checks eight scenarios: field selection, filters, variables, missing IDs, aliases/fragments, review mutation, validation error and unknown field. It prints responses so you can study the structure.

Read `../ANSWERS.md` for additional sample queries. Try a valid rating and then rating 7; examine HTTP status and `errors`. Observe the menu-query counter (global, only illustrative under concurrency). Production concerns include request complexity/depth limits, batching, authorization at the field/resource level and persisted queries. Maven dependencies and runtime were not available for verification in the preparation environment.
