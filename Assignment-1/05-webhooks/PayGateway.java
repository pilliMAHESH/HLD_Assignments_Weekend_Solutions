import com.sun.net.httpserver.*;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public class PayGateway {
    static final int PORT = 8091, MAX_ATTEMPTS = 5;
    static final String WEBHOOK_SECRET = "whsec_quickbite_demo_123";
    static boolean duplicateMode;
    static final Map<String, Map<String, Object>> PAYMENTS = new ConcurrentHashMap<>();
    static final List<Map<String, Object>> DELIVERIES = Collections.synchronizedList(new ArrayList<>());
    static final AtomicInteger SEQ = new AtomicInteger(5000);
    static final ScheduledExecutorService BANK = Executors.newScheduledThreadPool(2);
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    /**
     * Expose payment creation, lookup and delivery-attempt diagnostics; duplicate mode simulates
     * at-least-once delivery.
     */
    public static void main(String[] args) throws IOException {
        duplicateMode = List.of(args).contains("--duplicate");
        System.setProperty("sun.net.httpserver.nodelay", "true");
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/", Http.safe(PayGateway::route));
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        System.out.println("QuickPay gateway on http://localhost:" + PORT);
    }

    static void route(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath(), method = ex.getRequestMethod();
        if (path.equals("/payments") && method.equals("POST")) createPayment(ex);
        else if (path.startsWith("/payments/") && method.equals("GET")) {
            var p = PAYMENTS.get(path.substring("/payments/".length()));
            if (p == null) Http.send(ex, 404, Map.of("error", "no such payment"));
            else Http.send(ex, 200, p);
        } else if (path.equals("/deliveries") && method.equals("GET")) {
            synchronized (DELIVERIES) {
                Http.send(ex, 200, new ArrayList<>(DELIVERIES));
            }
        } else Http.send(ex, 200, Map.of("service", "QuickPay"));
    }

    /**
     * Accept the payment with 202 PENDING and schedule settlement instead of waiting for the bank.
     */
    static void createPayment(HttpExchange ex) throws IOException {
        var body = Http.body(ex);
        if (!(body.get("orderId") instanceof String orderId) || !(body.get("amount") instanceof Number amount) || !(body.get("webhookUrl") instanceof String webhookUrl)) {
            Http.send(ex, 400, Map.of("error", "orderId, amount and webhookUrl are required"));
            return;
        }
        String paymentId = "pay_" + SEQ.incrementAndGet();
        Map<String, Object> payment = new ConcurrentHashMap<>(Map.of("paymentId", paymentId, "orderId", orderId, "amount",
            amount.longValue(), "status", "PENDING"));
        PAYMENTS.put(paymentId, payment);
        BANK.schedule(() -> settle(payment, webhookUrl), 1500, TimeUnit.MILLISECONDS);
        Http.send(ex, 202, payment);
    }

    /**
     * Construct one stable event ID and dispatch notifications asynchronously, including
     * duplicates in chaos mode.
     */
    static void settle(Map<String, Object> payment, String webhookUrl) {
        boolean ok = ((Long) payment.get("amount")) <= 10_000;
        payment.put("status", ok ? "SUCCEEDED" : "FAILED");
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", "evt_" + UUID.randomUUID().toString().substring(0, 8));
        event.put("type", ok ? "payment.succeeded" : "payment.failed");
        event.put("createdAt", System.currentTimeMillis());
        event.put("data", new LinkedHashMap<>(payment));
        String json = Json.write(event);
        Thread.startVirtualThread(() -> deliverWithRetries(webhookUrl, (String) event.get("id"), json));
        if (duplicateMode) Thread.startVirtualThread(() -> deliverWithRetries(webhookUrl, (String) event.get("id"),
            json));
    }

    /**
     * Sign the timestamp and exact body together so modifications or timestamp replacement
     * invalidate the signature.
     */
    static String signatureHeader(String body, long unixSeconds) {
        return "t=" + unixSeconds + ",v1=" + hmacHex(WEBHOOK_SECRET, unixSeconds + "." + body);
    }

    /**
     * Use a fresh signature, bounded HTTP timeout and exponential delays; stop on any 2xx
     * response.
     */
    static void deliverWithRetries(String url, String eventId, String json) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).header("Content-Type",
                    "application/json").header("QuickPay-Signature", signatureHeader(json, System.currentTimeMillis() / 1000)).POST(HttpRequest.BodyPublishers.ofString(json)).build();
                int status = HTTP.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
                recordAttempt(eventId, attempt, status);
                if (status >= 200 && status < 300) return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                recordAttempt(eventId, attempt, String.valueOf(e));
            }
            if (attempt < MAX_ATTEMPTS) {
                try {
                    Thread.sleep(1000L <<(attempt - 1));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        System.out.println("Giving up on " + eventId);
    }

    /**
     * Store delivery outcome and timestamp for observing retries.
     */
    static void recordAttempt(String eventId, int attempt, Object result) {
        DELIVERIES.add(Map.of("eventId", eventId, "attempt", attempt, "result", result, "at", System.currentTimeMillis()));
        System.out.println("[webhook] " + eventId + " attempt " + attempt + " -> " + result);
    }

    /**
     * Generate a hexadecimal HMAC-SHA256 over the supplied UTF-8 message.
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
