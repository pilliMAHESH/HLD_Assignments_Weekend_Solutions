import com.sun.net.httpserver.*;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public class MerchantApp {
    static final int PORT = 8092;
    static final String GATEWAY = "http://localhost:8091", WEBHOOK_SECRET = "whsec_quickbite_demo_123";
    static final long TOLERANCE_SECONDS = 300;
    static final Map<String, Map<String, Object>> ORDERS = new ConcurrentHashMap<>();
    static final Set<String> PROCESSED_EVENTS = ConcurrentHashMap.newKeySet();
    static final AtomicInteger SEQ = new AtomicInteger(700), RECEIVED = new AtomicInteger(), DUPLICATES = new AtomicInteger(),
    REJECTED = new AtomicInteger(), FLAKY_FAILURES_LEFT = new AtomicInteger();
    static final HttpClient HTTP = HttpClient.newHttpClient();

    /**
     * Start the callback receiver; flaky mode simulates two temporary failures.
     */
    public static void main(String[] args) throws IOException {
        if (List.of(args).contains("--flaky")) FLAKY_FAILURES_LEFT.set(2);
        System.setProperty("sun.net.httpserver.nodelay", "true");
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/", Http.safe(MerchantApp::route));
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        System.out.println("Merchant app on http://localhost:" + PORT);
    }

    static void route(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath(), method = ex.getRequestMethod();
        if (path.equals("/orders") && method.equals("POST")) createOrder(ex);
        else if (path.startsWith("/orders/") && method.equals("GET")) {
            var o = ORDERS.get(path.substring("/orders/".length()));
            if (o == null) Http.send(ex, 404, Map.of("error", "no such order"));
            else Http.send(ex, 200, o);
        } else if (path.equals("/webhooks/quickpay") && method.equals("POST")) receiveWebhook(ex);
        else if (path.equals("/stats")) Http.send(ex, 200, Map.of("received", RECEIVED.get(), "duplicatesIgnored",
            DUPLICATES.get(), "rejected", REJECTED.get()));
        else Http.send(ex, 404, Map.of("error", "not found"));
    }

    /**
     * Save an order in pending state and ask the gateway to start payment; return before bank
     * settlement.
     */
    static void createOrder(HttpExchange ex) throws IOException {
        var body = Http.body(ex);
        if (!(body.get("amount") instanceof Number amount) || amount.longValue() <= 0) {
            Http.send(ex, 400, Map.of("error", "amount must be a positive number"));
            return;
        }
        String orderId = "ord_" + SEQ.incrementAndGet();
        Map<String, Object> order = new ConcurrentHashMap<>(Map.of("orderId", orderId, "amount", amount.longValue(),
            "status", "PENDING_PAYMENT"));
        ORDERS.put(orderId, order);
        try {
            String req = Json.write(Map.of("orderId", orderId, "amount", amount.longValue(), "webhookUrl", "http://localhost:" + PORT + "/webhooks/quickpay"));
            var resp = HTTP.send(HttpRequest.newBuilder(URI.create(GATEWAY + "/payments")).header("Content-Type",
                "application/json").POST(HttpRequest.BodyPublishers.ofString(req)).build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 202) throw new IOException("Gateway rejected payment");
            if (Json.parse(resp.body()) instanceof Map<?, ?> p && p.get("paymentId") instanceof String pid) order.put("paymentId",
                pid);
        } catch (Exception e) {
            ORDERS.remove(orderId);
            Http.send(ex, 502, Map.of("error", "payment gateway unreachable"));
            return;
        }
        Http.send(ex, 201, order);
    }

    /**
     * Verify the timestamp and raw body signature before processing; deduplicate event IDs and
     * preserve a successful terminal payment from a late failure.
     */
    static void receiveWebhook(HttpExchange ex) throws IOException {
        RECEIVED.incrementAndGet();
        String rawBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String sigHeader = ex.getRequestHeaders().getFirst("QuickPay-Signature");
        if (FLAKY_FAILURES_LEFT.getAndDecrement() > 0) {
            Http.send(ex, 503, Map.of("error", "temporarily unavailable"));
            return;
        }
        try {
            if (sigHeader == null) throw new IllegalArgumentException();
            Map<String, String> parts = new HashMap<>();
            for (String part : sigHeader.split(",")) {
                String[] kv = part.split("=", 2);
                if (kv.length != 2) throw new IllegalArgumentException();
                parts.put(kv[0].trim(), kv[1].trim());
            }
            long t = Long.parseLong(parts.get("t"));
            long now = System.currentTimeMillis() / 1000;
            if (t < now - TOLERANCE_SECONDS || t > now + TOLERANCE_SECONDS) throw new IllegalArgumentException();
            String expected = hmacHex(WEBHOOK_SECRET, t + "." + rawBody);
            String actual = parts.get("v1");
            if (actual == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII), actual.getBytes(StandardCharsets.US_ASCII))) throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) {
            REJECTED.incrementAndGet();
            Http.send(ex, 401, Map.of("error", "Invalid signature"));
            return;
        }
        Map<String, Object> event = Http.parseObject(rawBody);
        String eventId = (String) event.get("id");
        if (eventId == null || !(event.get("data") instanceof Map<?, ?>)) {
            Http.send(ex, 400, Map.of("error", "Invalid event"));
            return;
        }
        if (!PROCESSED_EVENTS.add(eventId)) {
            DUPLICATES.incrementAndGet();
            Http.send(ex, 200, Map.of("result", "duplicate"));
            return;
        }
        Map<?, ?> data = (Map<?, ?>) event.get("data");
        Object orderId = data.get("orderId");
        var order = orderId instanceof String id ? ORDERS.get(id) : null;
        if (order != null) {
            if ("payment.succeeded".equals(event.get("type"))) order.put("status", "PAID");
            else if ("payment.failed".equals(event.get("type"))) order.compute("status", (k, v) -> "PAID".equals(v) ? v : "PAYMENT_FAILED");
        } else System.out.println("Unknown order " + orderId);
        Http.send(ex, 200, Map.of("result", "ok"));
    }

    /**
     * Compute the expected MAC with the shared demo secret; compare in constant time in
     * receiveWebhook.
     */
    static String hmacHex(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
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
        if (bytes.length > 0) ex.getResponseHeaders().set("Content-Type", "application/json");
        System.out.printf("%-6s %-40s -> %d%n", ex.getRequestMethod(), ex.getRequestURI(), status);
        if (bytes.length == 0) ex.sendResponseHeaders(status, -1);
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
        if (raw.isBlank()) throw new BadRequest("Request body is required");
        Object parsed;
        try {
            parsed = Json.parse(raw);
        } catch (RuntimeException e) {
            throw new BadRequest("Malformed JSON: " + e.getMessage());
        }
        if (!(parsed instanceof Map)) throw new BadRequest("Body must be a JSON object");
        return (Map<String, Object>) parsed;
    }

    static Map<String, String> query(HttpExchange ex) {
        Map<String, String> q = new LinkedHashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) return q;
        for (String pair : raw.split("&")) {
            String[] kv = pair.split("=", 2);
            q.put(java.net.URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length > 1 ? java.net.URLDecoder.decode(kv[1],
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
            if (p.i != s.length()) throw new IllegalArgumentException("Unexpected text at position " + p.i);
            return v;
        } catch (IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("Unexpected end of JSON");
        }
    }

    static String write(Object o) {
        if (o == null) return "null";
        if (o instanceof String s) return quote(s);
        if (o instanceof Number || o instanceof Boolean) return o.toString();
        if (o instanceof Enum<?> e) return quote(e.name());
        if (o instanceof Map<?, ?> m) {
            StringJoiner j = new StringJoiner(",", "{", "}");
            m.forEach((k, v) -> j.add(quote(String.valueOf(k)) + ":" + write(v)));
            return j.toString();
        }
        if (o instanceof Collection<?> c) {
            StringJoiner j = new StringJoiner(",", "[", "]");
            for (Object v : c) j.add(write(v));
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
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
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
                } while (true) {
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
                } while (true) {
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
            if (c == '"') return str();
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
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            if (st == i) throw new IllegalArgumentException("Unexpected character at " + i);
            String n = s.substring(st, i);
            return n.matches("-?\\d+") ?(Object) Long.parseLong(n) : Double.parseDouble(n);
        }
        String str() {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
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
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }
        void expect(char c) {
            ws();
            if (i >= s.length() || s.charAt(i) != c) throw new IllegalArgumentException("Expected '" + c + "' at position " + i);
            i++;
        }
    }
}
