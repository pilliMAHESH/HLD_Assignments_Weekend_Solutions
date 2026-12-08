package lab;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.*;
import graphql.*;
import graphql.schema.*;
import graphql.schema.idl.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class GraphQLServer {
    static final int PORT = 8086;

    public record Restaurant(String id, String name, String cuisine, double rating, int deliveryMinutes) {
    }

    public record MenuItem(String id, String restaurantId, String name, int price, boolean veg, boolean bestseller) {
    }

    public record Review(String id, String restaurantId, String author, int rating, String comment) {
    }
    static final List<Restaurant> RESTAURANTS = List.of(new Restaurant("r1", "Dosa Junction", "South Indian", 4.5,
        25), new Restaurant("r2", "Biryani Brothers", "Hyderabadi", 4.3, 35), new Restaurant("r3", "Punjab Da Dhaba",
        "North Indian", 4.1, 30), new Restaurant("r4", "Idli Express", "South Indian", 4.6, 20), new Restaurant("r5",
        "Wok This Way", "Chinese", 3.9, 40));
    static final List<MenuItem> MENU = List.of(new MenuItem("m1", "r1", "Masala Dosa", 129, true, true), new MenuItem("m2",
        "r1", "Rava Dosa", 149, true, false), new MenuItem("m3", "r1", "Filter Coffee", 49, true, true), new MenuItem("m4",
        "r2", "Chicken Dum Biryani", 299, false, true), new MenuItem("m5", "r2", "Veg Biryani", 219, true, false),
        new MenuItem("m6", "r2", "Double Ka Meetha", 99, true, false), new MenuItem("m7", "r3", "Butter Chicken",
        329, false, true), new MenuItem("m8", "r3", "Dal Makhani", 229, true, true), new MenuItem("m9", "r3", "Garlic Naan",
        59, true, false), new MenuItem("m10", "r4", "Ghee Podi Idli", 119, true, true), new MenuItem("m11", "r4",
        "Medu Vada", 79, true, false), new MenuItem("m12", "r5", "Hakka Noodles", 189, true, true), new MenuItem("m13",
        "r5", "Chilli Chicken", 249, false, false));
    static final List<Review> REVIEWS = new CopyOnWriteArrayList<>(List.of(new Review("v1", "r1", "Asha", 5, "Crispiest dosa in Koramangala"),
        new Review("v2", "r1", "Rahul", 4, "Coffee could be stronger"), new Review("v3", "r2", "Imran", 5, "Proper dum biryani"),
        new Review("v4", "r3", "Simran", 4, null), new Review("v5", "r4", "Karthik", 5, "Podi idli is unreal")));
    static final AtomicInteger REVIEW_SEQ = new AtomicInteger(5), MENU_QUERIES = new AtomicInteger();

    /**
     * Resolve optional cuisine filtering; null means no filter.
     */
    static List<Restaurant> restaurants(DataFetchingEnvironment env) {
        String cuisine = env.getArgument("cuisine");
        return RESTAURANTS.stream().filter(r -> cuisine == null || r.cuisine().equalsIgnoreCase(cuisine)).toList();
    }

    /**
     * Resolve by ID and return null for the nullable schema field when missing.
     */
    static Restaurant restaurant(DataFetchingEnvironment env) {
        String id = env.getArgument("id");
        return RESTAURANTS.stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
    }

    /**
     * Use the parent restaurant from the resolver environment. Count each nested lookup to expose
     * the N+1 problem.
     */
    static List<MenuItem> menu(DataFetchingEnvironment env) {
        Restaurant r = env.getSource();
        boolean vegOnly = Boolean.TRUE.equals(env.getArgument("vegOnly"));
        MENU_QUERIES.incrementAndGet();
        return MENU.stream().filter(m -> m.restaurantId().equals(r.id()) && (!vegOnly || m.veg())).toList();
    }

    /**
     * Return the newest reviews, respecting the requested limit.
     */
    static List<Review> reviews(DataFetchingEnvironment env) {
        Restaurant r = env.getSource();
        int last = env.getArgument("last");
        if (last < 0) throw new IllegalArgumentException("last must be nonnegative");
        List<Review> mine = new ArrayList<>(REVIEWS.stream().filter(v -> v.restaurantId().equals(r.id())).toList());
        Collections.reverse(mine);
        return mine.subList(0, Math.min(last, mine.size()));
    }

    /**
     * Validate the restaurant and rating before storing a new review with a unique ID.
     */
    static Review addReview(DataFetchingEnvironment env) {
        Map<String, Object> input = env.getArgument("input");
        String id = (String) input.get("restaurantId");
        int rating = (Integer) input.get("rating");
        if (RESTAURANTS.stream().noneMatch(r -> r.id().equals(id))) throw new IllegalArgumentException("No restaurant " + id);
        if (rating < 1 || rating > 5) throw new IllegalArgumentException("rating must be 1..5");
        Review review = new Review("v" + REVIEW_SEQ.incrementAndGet(), id, "guest", rating, (String) input.get("comment"));
        REVIEWS.add(review);
        return review;
    }

    /**
     * Load the SDL contract and wire field names to Java resolvers rather than hard-coding
     * response shapes.
     */
    static GraphQL buildGraphQL() throws IOException {
        String sdl;
        try (var in = GraphQLServer.class.getResourceAsStream("/schema.graphqls")) {
            sdl = new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
        }
        RuntimeWiring wiring = RuntimeWiring.newRuntimeWiring().type("Query", t -> t.dataFetcher("restaurants", GraphQLServer::restaurants).dataFetcher("restaurant",
            GraphQLServer::restaurant)).type("Restaurant", t -> t.dataFetcher("menu", GraphQLServer::menu).dataFetcher("reviews",
            GraphQLServer::reviews)).type("Mutation", t -> t.dataFetcher("addReview", GraphQLServer::addReview)).build();
        return GraphQL.newGraphQL(new SchemaGenerator().makeExecutableSchema(new SchemaParser().parse(sdl), wiring)).build();
    }
    static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Expose GraphQL and REST comparison endpoints plus a browser playground.
     */
    public static void main(String[] args) throws IOException {
        GraphQL graphQL = buildGraphQL();
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/graphql", ex -> handleGraphQL(ex, graphQL));
        server.createContext("/rest/restaurants", GraphQLServer::handleRest);
        server.createContext("/", ex -> send(ex, 200, "text/html; charset=utf-8", Playground.HTML.getBytes(StandardCharsets.UTF_8)));
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        System.out.println("GraphQL on http://localhost:" + PORT);
    }

    /**
     * Deserialize the request, execute the schema with variables, and serialize data/errors as a
     * GraphQL response.
     */
    @SuppressWarnings("unchecked")
    static void handleGraphQL(HttpExchange ex, GraphQL graphQL) throws IOException {
        try {
            if (!ex.getRequestMethod().equals("POST")) {
                send(ex, 405, "application/json", "{\"error\":\"Use POST\"}".getBytes());
                return;
            }
            Map<String, Object> body = JSON.readValue(ex.getRequestBody(), Map.class);
            Map<String, Object> variables = (Map<String, Object>) body.getOrDefault("variables", Map.of());
            MENU_QUERIES.set(0);
            ExecutionResult result = graphQL.execute(ExecutionInput.newExecutionInput().query((String) body.get("query")).variables(variables == null ? Map.of() : variables).operationName((String) body.get("operationName")).build());
            System.out.printf("menu table queried %d time(s), errors=%d%n", MENU_QUERIES.get(), result.getErrors().size());
            send(ex, 200, "application/json", JSON.writeValueAsBytes(result.toSpecification()));
        } catch (Exception e) {
            send(ex, 400, "application/json", JSON.writeValueAsBytes(Map.of("error", String.valueOf(e.getMessage()))));
        }
    }

    /**
     * Provide fixed REST payloads for comparing request count and over-fetching.
     */
    static void handleRest(HttpExchange ex) throws IOException {
        String[] p = ex.getRequestURI().getPath().split("/");
        Object payload;
        if (p.length == 3) payload = RESTAURANTS;
        else if (p.length == 5 && p[4].equals("menu")) payload = MENU.stream().filter(m -> m.restaurantId().equals(p[3])).toList();
        else {
            send(ex, 404, "application/json", "{\"error\":\"not found\"}".getBytes());
            return;
        }
        send(ex, 200, "application/json", JSON.writeValueAsBytes(payload));
    }

    static void send(HttpExchange ex, int status, String type, byte[] bytes) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
final class Playground {
    static final String HTML = """
<!doctype html><meta charset="utf-8"><title>QuickBite GraphQL</title><style>body{font:16px system-ui;max-width:800px;margin:40px auto}textarea{width:100%;height:140px}pre{white-space:pre-wrap;background:#eee;padding:15px}</style><h1>QuickBite GraphQL</h1><textarea id="q">{ restaurants(cuisine: "South Indian") { name rating menu(vegOnly: true) { name price } } }</textarea><p>Variables (JSON)</p><textarea id="v">{}</textarea><button id="go">Execute</button><pre id="out"></pre><script>const $=id=>document.getElementById(id);$('go').onclick=async()=>{try{let r=await fetch('/graphql',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({query:$('q').value,variables:JSON.parse($('v').value)})});$('out').textContent=JSON.stringify(await r.json(),null,2);}catch(e){$('out').textContent=e;}};</script>
""";
}
