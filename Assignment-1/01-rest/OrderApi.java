import com.sun.net.httpserver.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public class OrderApi {
    static final int PORT = 8081;

    enum Status {
        PLACED, PREPARING, OUT_FOR_DELIVERY, DELIVERED, CANCELLED
    }

    record MenuItem(String itemId, String name, int price) {
    }

    record Item(String itemId, int qty) {
    }

    record Order(String id, String customerId, List<Item> items, int total, Status status, String createdAt) {
        Order withStatus(Status s) {
            return new Order(id, customerId, items, total, s, createdAt);
        }
    }

    static final Map<String, MenuItem> MENU = new LinkedHashMap<>();
    static {
        for (var m : List.of(new MenuItem("paneer-tikka", "Paneer Tikka", 249),
                new MenuItem("masala-dosa", "Masala Dosa",
                        129),
                new MenuItem("veg-biryani", "Veg Biryani", 219), new MenuItem("gulab-jamun", "Gulab Jamun", 79)))
            MENU.put(m.itemId(),
                    m);
    }
    static final Map<String, Order> ORDERS = Collections.synchronizedMap(new LinkedHashMap<>());
    static final Map<String, String> IDEMPOTENCY_KEYS = new ConcurrentHashMap<>();
    static final AtomicInteger SEQ = new AtomicInteger(1000);

    /**
     * Register HTTP handlers explicitly so the lab exposes routing and request
     * execution without a
     * framework.
     */
    public static void main(String[] args) throws IOException {
        System.setProperty("sun.net.httpserver.nodelay", "true");
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/menu", Http.safe(OrderApi::menu));
        server.createContext("/orders", Http.safe(OrderApi::orders));
        server.createContext("/admin/orders", Http.safe(OrderApi::adminAdvance));
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        System.out.println("QuickBite Order API running on http://localhost:" + PORT);
    }

    /**
     * Read the server-owned price list; the client never supplies authoritative
     * prices.
     */
    static void menu(HttpExchange ex) throws IOException {
        if (!ex.getRequestMethod().equals("GET")) {
            Http.methodNotAllowed(ex, "GET");
            return;
        }
        Http.send(ex, 200, new ArrayList<>(MENU.values()));
    }

    /**
     * Dispatch by resource path and verb; return 405 for unsupported methods.
     */
    static void orders(HttpExchange ex) throws IOException {
        String[] parts = ex.getRequestURI().getPath().split("/");
        String method = ex.getRequestMethod();
        if (parts.length == 2) {
            switch (method) {
                case "POST" -> createOrder(ex);
                case "GET" -> listOrders(ex);
                default -> Http.methodNotAllowed(ex, "GET, POST");
            }
        } else if (parts.length == 3) {
            switch (method) {
                case "GET" -> getOrder(ex, parts[2]);
                case "PATCH" -> patchOrder(ex, parts[2]);
                default -> Http.methodNotAllowed(ex, "GET, PATCH");
            }
        } else
            Http.send(ex, 404, Map.of("error", "No such resource"));
    }

    /**
     * Validate quantities and prices, then atomically create an order or replay a
     * prior request.
     * The same monitor protects both maps because a check-then-write sequence must
     * not interleave.
     */
    static void createOrder(HttpExchange ex) throws IOException {
        Map<String, Object> body = Http.body(ex);
        String idemKey = ex.getRequestHeaders().getFirst("Idempotency-Key");
        Order order;
        boolean replay = false;
        synchronized (ORDERS) {
            String existing = idemKey == null ? null : IDEMPOTENCY_KEYS.get(idemKey);
            if (existing != null) {
                order = ORDERS.get(existing);
                replay = true;
            } else {
                if (!(body.get("customerId") instanceof String customer) || customer.isBlank())
                    throw new Http.BadRequest("customerId is required");
                if (!(body.get("items") instanceof List<?> rows) || rows.isEmpty())
                    throw new Http.BadRequest("items must not be empty");
                List<Item> items = new ArrayList<>();
                int total = 0;
                for (Object row : rows) {
                    if (!(row instanceof Map<?, ?> m) || !(m.get("itemId") instanceof String itemId)
                            || !MENU.containsKey(itemId) || !(m.get("qty") instanceof Number qty)
                            || qty.doubleValue() != qty.intValue() || qty.intValue() < 1 || qty.intValue() > 20)
                        throw new Http.BadRequest("invalid itemId or qty (1..20)");
                    items.add(new Item(itemId, qty.intValue()));
                    total = Math.addExact(total, MENU.get(itemId).price() * qty.intValue());
                }
                String id = "ord_" + SEQ.incrementAndGet();
                order = new Order(id, customer, List.copyOf(items), total, Status.PLACED,
                        java.time.Instant.now().toString());
                ORDERS.put(id, order);
                if (idemKey != null)
                    IDEMPOTENCY_KEYS.put(idemKey, id);
            }
        }
        ex.getResponseHeaders().set("Location", "/orders/" + order.id());
        if (replay)
            ex.getResponseHeaders().set("Idempotent-Replayed", "true");
        Http.send(ex, replay ? 200 : 201, order);
    }

    /**
     * Return the stored resource or 404 instead of a successful response with
     * missing data.
     */
    static void getOrder(HttpExchange ex, String id) throws IOException {
        Order o = ORDERS.get(id);
        if (o == null)
            Http.send(ex, 404, Map.of("error", "Unknown order " + id));
        else
            Http.send(ex, 200, o);
    }

    /**
     * Validate pagination, snapshot the shared map under its lock, then filter and
     * page
     * consistently.
     */
    static void listOrders(HttpExchange ex) throws IOException {
        Map<String, String> q = Http.query(ex);
        Status status;
        int limit, offset;
        try {
            status = q.containsKey("status") ? Status.valueOf(q.get("status")) : null;
            limit = Integer.parseInt(q.getOrDefault("limit", "10"));
            offset = Integer.parseInt(q.getOrDefault("offset", "0"));
            if (limit < 1 || limit > 50 || offset < 0)
                throw new IllegalArgumentException();
            limit = Math.min(50, limit);
        } catch (IllegalArgumentException e) {
            throw new Http.BadRequest("invalid status, limit or offset");
        }
        List<Order> filtered;
        synchronized (ORDERS) {
            filtered = ORDERS.values().stream().filter(o -> status == null || o.status() == status).toList();
        }
        Http.send(ex, 200,
                Map.of("items", filtered.stream().skip(offset).limit(limit).toList(), "total", filtered.size(),
                        "limit", limit, "offset", offset));
    }

    /**
     * Enforce the PLACED-only cancellation rule atomically with the update; 409
     * represents a
     * business conflict.
     */
    static void patchOrder(HttpExchange ex, String id) throws IOException {
        Map<String, Object> body = Http.body(ex);
        synchronized (ORDERS) {
            Order o = ORDERS.get(id);
            if (o == null) {
                Http.send(ex, 404, Map.of("error", "Unknown order"));
                return;
            }
            if (!"CANCELLED".equals(body.get("status")))
                throw new Http.BadRequest("Only CANCELLED is allowed");
            if (o.status() != Status.PLACED) {
                Http.send(ex, 409, Map.of("error", "cannot cancel an order that is " + o.status()));
                return;
            }
            o = o.withStatus(Status.CANCELLED);
            ORDERS.put(id, o);
            Http.send(ex, 200, o);
        }
    }

    /**
     * Simulate the kitchen while preserving cancellation as a terminal state.
     */
    static void adminAdvance(HttpExchange ex) throws IOException {
        String[] parts = ex.getRequestURI().getPath().split("/");
        if (!ex.getRequestMethod().equals("POST") || parts.length != 5 || !parts[4].equals("advance")) {
            Http.send(ex, 404, Map.of("error", "Use POST /admin/orders/{id}/advance"));
            return;
        }
        synchronized (ORDERS) {
            Order o = ORDERS.get(parts[3]);
            if (o == null) {
                Http.send(ex, 404, Map.of("error", "Order not found"));
                return;
            }
            Status next = switch (o.status()) {
                case PLACED -> Status.PREPARING;
                case PREPARING -> Status.OUT_FOR_DELIVERY;
                default -> Status.DELIVERED;
            };
            if (o.status() == Status.CANCELLED)
                next = Status.CANCELLED;
            Order updated = o.withStatus(next);
            ORDERS.put(o.id(), updated);
            Http.send(ex, 200, updated);
        }
    }
}

final class Http {
    static final class BadRequest extends RuntimeException {
        BadRequest(String m) {
            super(m);
        }
    }

    static HttpHandler safe(HttpHandler h) {
        return ex -> {
            try {
                h.handle(ex);
            } catch (UnsupportedOperationException e) {
                trySend(ex, 501, Map.of("error", e.getMessage()));
            } catch (BadRequest e) {
                trySend(ex, 400, Map.of("error", e.getMessage()));
            } catch (Exception e) {
                e.printStackTrace();
                trySend(ex, 500, Map.of("error", "Server bug: " + e));
            } finally {
                ex.close();
            }
        };
    }

    private static void trySend(HttpExchange ex, int status, Object body) {
        try {
            send(ex, status, body);
        } catch (Exception ignored) {
        }
    }

    static void send(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = body == null ? new byte[0] : Json.write(body).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 0)
            ex.getResponseHeaders().set("Content-Type", "application/json");
        System.out.printf("%-6s %-40s -> %d%n", ex.getRequestMethod(), ex.getRequestURI(), status);
        if (bytes.length == 0)
            ex.sendResponseHeaders(status, -1);
        else {
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
        }
        ex.close();
    }

    static void methodNotAllowed(HttpExchange ex, String allow) throws IOException {
        ex.getResponseHeaders().set("Allow", allow);
        send(ex, 405, Map.of("error", ex.getRequestMethod() + " not allowed here. Allowed: " + allow));
    }

    static Map<String, Object> body(HttpExchange ex) throws IOException {
        return parseObject(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> parseObject(String raw) {
        if (raw.isBlank())
            throw new BadRequest("Request body is required");
        Object parsed;
        try {
            parsed = Json.parse(raw);
        } catch (RuntimeException e) {
            throw new BadRequest("Malformed JSON: " + e.getMessage());
        }
        if (!(parsed instanceof Map))
            throw new BadRequest("Body must be a JSON object");
        return (Map<String, Object>) parsed;
    }

    static Map<String, String> query(HttpExchange ex) {
        Map<String, String> q = new LinkedHashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null)
            return q;
        for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            q.put(java.net.URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                    kv.length > 1 ? java.net.URLDecoder.decode(kv[1],
                            StandardCharsets.UTF_8) : "");
        }
        return q;
    }
}

final class Json {

    static Object parse(String s) {
        Parser p = new Parser(s);
        try {
            Object v = p.value();
            p.ws();
            if (p.i != s.length())
                throw new IllegalArgumentException("Unexpected text at position " + p.i);
            return v;
        } catch (IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("Unexpected end of JSON");
        }
    }

    static String write(Object o) {
        if (o == null)
            return "null";
        if (o instanceof String s)
            return quote(s);
        if (o instanceof Number || o instanceof Boolean)
            return o.toString();
        if (o instanceof Enum<?> e)
            return quote(e.name());
        if (o instanceof Map<?, ?> m) {
            StringJoiner j = new StringJoiner(",", "{", "}");
            m.forEach((k, v) -> j.add(quote(String.valueOf(k)) + ":" + write(v)));
            return j.toString();
        }
        if (o instanceof Collection<?> c) {
            StringJoiner j = new StringJoiner(",", "[", "]");
            for (Object v : c)
                j.add(write(v));
            return j.toString();
        }
        if (o instanceof Record r) {
            Map<String, Object> m = new LinkedHashMap<>();
            try {
                for (var rc : r.getClass().getRecordComponents()) {
                    var a = rc.getAccessor();
                    a.setAccessible(true);
                    m.put(rc.getName(), a.invoke(r));
                }
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
            return write(m);
        }
        return quote(o.toString());
    }

    private static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20)
                        b.append(String.format("\\u%04x", (int) c));
                    else
                        b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }

    private static final class Parser {
        final String s;
        int i;

        Parser(String s) {
            this.s = s;
        }

        Object value() {
            ws();
            char c = s.charAt(i);
            if (c == '{') {
                i++;
                Map<String, Object> m = new LinkedHashMap<>();
                ws();
                if (s.charAt(i) == '}') {
                    i++;
                    return m;
                }
                while (true) {
                    ws();
                    String k = str();
                    expect(':');
                    m.put(k, value());
                    ws();
                    if (s.charAt(i) == ',') {
                        i++;
                        continue;
                    }
                    expect('}');
                    return m;
                }
            }
            if (c == '[') {
                i++;
                List<Object> l = new ArrayList<>();
                ws();
                if (s.charAt(i) == ']') {
                    i++;
                    return l;
                }
                while (true) {
                    l.add(value());
                    ws();
                    if (s.charAt(i) == ',') {
                        i++;
                        continue;
                    }
                    expect(']');
                    return l;
                }
            }
            if (c == '"')
                return str();
            if (s.startsWith("true", i)) {
                i += 4;
                return true;
            }
            if (s.startsWith("false", i)) {
                i += 5;
                return false;
            }
            if (s.startsWith("null", i)) {
                i += 4;
                return null;
            }
            int st = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0)
                i++;
            if (st == i)
                throw new IllegalArgumentException("Unexpected character at " + i);
            String n = s.substring(st, i);
            return n.matches("-?\\d+") ? (Object) Long.parseLong(n) : Double.parseDouble(n);
        }

        String str() {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (true) {
                char c = s.charAt(i++);
                if (c == '"')
                    return b.toString();
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                char e = s.charAt(i++);
                switch (e) {
                    case 'n' -> b.append('\n');
                    case 't' -> b.append('\t');
                    case 'r' -> b.append('\r');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'u' -> {
                        b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                    }
                    default -> b.append(e);
                }
            }
        }

        void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i)))
                i++;
        }

        void expect(char c) {
            ws();
            if (i >= s.length() || s.charAt(i) != c)
                throw new IllegalArgumentException("Expected '" + c + "' at position " + i);
            i++;
        }
    }
}
