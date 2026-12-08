import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Additional GraphQL driver for the completed lab. Start GraphQLServer with
 * Maven first, then run this file with Java 21. No Maven dependencies are
 * required for the driver itself; it exercises the actual HTTP endpoint.
 */
public class Check {
    static final URI URL = URI.create("http://localhost:8086/graphql");
    static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();
    static int passed, failed;

    public static void main(String[] args) throws Exception {
        test("Cuisine filter and nested vegetarian menus", () -> {
            String body = query("""
                    { restaurants(cuisine: "South Indian") {
                        name menu(vegOnly: true) { name veg }
                    } }
                    """, "{}");
            expect(body.contains("Dosa Junction") && body.contains("Idli Express"), "missing matching restaurants");
            expect(!body.contains("Biryani Brothers") && !body.contains("\"veg\":false"), "filter failed");
            expect(!body.contains("\"errors\""), body);
        });
        test("Field selection does not return unrequested fields", () -> {
            String body = query("{ restaurants { name deliveryMinutes } }", "{}");
            expect(body.contains("deliveryMinutes") && !body.contains("\"rating\""), body);
        });
        test("Variable-based query", () -> {
            String body = query("query Find($id: ID!) { restaurant(id: $id) { id name } }", "{\"id\":\"r2\"}");
            expect(body.contains("Biryani Brothers") && !body.contains("\"errors\""), body);
        });
        test("Unknown ID is nullable", () -> {
            String body = query("{ restaurant(id: \"missing\") { name } }", "{}");
            expect(body.contains("\"restaurant\":null") && !body.contains("\"errors\""), body);
        });
        test("Aliases and fragment", () -> {
            String body = query("""
                    { first: restaurant(id: "r1") { ...Card }
                      second: restaurant(id: "r4") { ...Card } }
                    fragment Card on Restaurant { name rating deliveryMinutes }
                    """, "{}");
            expect(body.contains("\"first\"") && body.contains("\"second\"") && !body.contains("\"errors\""), body);
        });
        test("Valid review mutation", () -> {
            String comment = "driver-review-" + System.nanoTime();
            String body = query("mutation { addReview(input: { restaurantId: \"r1\", rating: 5, comment: \""
                    + comment + "\" }) { id rating comment } }", "{}");
            expect(body.contains(comment) && body.contains("\"rating\":5") && !body.contains("\"errors\""), body);
            String reviews = query("{ restaurant(id: \"r1\") { reviews(last: 1) { comment } } }", "{}");
            expect(reviews.contains(comment), "review was not stored: " + reviews);
        });
        test("Invalid rating returns GraphQL errors", () -> {
            String body = query("mutation { addReview(input: {restaurantId: \"r1\", rating: 7}) {id} }", "{}");
            expect(body.contains("\"errors\""), body);
        });
        test("Unknown schema field returns GraphQL errors", () -> {
            expect(query("{ restaurants { owner } }", "{}").contains("\"errors\""), "expected validation errors");
        });
        System.out.printf("%n%d passed, %d failed%n", passed, failed);
        if (failed > 0) System.exit(1);
    }

    static String query(String query, String variables) throws Exception {
        String escaped = query.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t");
        String request = "{\"query\":\"" + escaped + "\",\"variables\":" + variables + "}";
        var response = CLIENT.send(HttpRequest.newBuilder(URL)
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(request)).build(), HttpResponse.BodyHandlers.ofString());
        expect(response.statusCode() == 200, "HTTP " + response.statusCode() + ": " + response.body());
        System.out.println("  Response: " + response.body());
        return response.body().replaceAll("\\s*:\\s*", ":");
    }

    interface Test { void run() throws Exception; }

    static void test(String label, Test test) {
        try {
            test.run();
            passed++;
            System.out.println("[PASS] " + label);
        } catch (Throwable ex) {
            failed++;
            System.out.println("[FAIL] " + label + ": " + ex);
        }
    }

    static void expect(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
