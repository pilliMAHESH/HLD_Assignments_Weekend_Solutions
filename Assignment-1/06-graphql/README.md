# 06 — GraphQL

Requires Java 21 and Maven. Run `mvn compile exec:java` in this directory, then open http://localhost:8086. The schema defines queries and mutations; Java resolvers handle filters, nested menu fields and validated reviews.

```graphql
query Home {
  restaurants(cuisine: "South Indian") {
    name rating menu(vegOnly: true) { name price }
  }
}
```

The written answers (`../ANSWERS.md`) include all requested queries, aliases, fragments, variables, error examples and N+1 discussion. Maven downloads the required dependencies on the first build.

## Driver / verification

After starting the Maven server, run `java Check.java` from this folder. This newly added driver uses the JDK HTTP client. It is not an original instructor checker.

## Study guide

Read [IMPLEMENTATION.md](IMPLEMENTATION.md) for method-by-method code flow, design rationale, failure cases, diagrams and independent practice.
