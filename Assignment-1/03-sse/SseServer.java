import com.sun.net.httpserver.*;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.*;

public class SseServer {
    static final int PORT = 8083;
    static final List<String> LIFECYCLE = List.of("PLACED", "ACCEPTED", "PREPARING", "OUT_FOR_DELIVERY", "DELIVERED");
    static final class TrackedOrder {
        final String id;
        final ReentrantLock lock = new ReentrantLock();
        final Condition changed = lock.newCondition();
        final List<Map<String, Object>> history = new ArrayList<>();
        TrackedOrder(String id) {
            this.id = id;
            record(0);
        }

        /**
         * Retain each immutable status snapshot so a reconnecting client can replay its missing
         * events.
         */
        void record(int step) {
            history.add(Map.of("orderId", id, "status", LIFECYCLE.get(step), "version", history.size() + 1, "changedAt",
                System.currentTimeMillis()));
        }

        /**
         * Append under the order lock, then notify every stream waiting for a new event.
         */
        void advance() {
            lock.lock();
            try {
                record(history.size());
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }
        boolean isDone() {
            return history.size() == LIFECYCLE.size();
        }
    }
    static final Map<String, TrackedOrder> ORDERS = new ConcurrentHashMap<>();
    static final AtomicInteger SEQ = new AtomicInteger(100);
    static final ScheduledExecutorService KITCHEN = Executors.newScheduledThreadPool(2);

    /**
     * A virtual thread per HTTP exchange is suitable for this blocking streaming lab.
     */
    public static void main(String[] args) throws IOException {
        System.setProperty("sun.net.httpserver.nodelay", "true");
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/", Http.safe(SseServer::route));
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        System.out.println("SSE server on http://localhost:" + PORT);
    }

    /**
     * Serve the demo page, create an order, or open a status event stream.
     */
    static void route(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        String[] parts = path.split("/");
        String method = ex.getRequestMethod();
        if (path.equals("/") && method.equals("GET")) {
            byte[] html = TrackerPage.HTML.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, html.length);
            ex.getResponseBody().write(html);
            ex.close();
        } else if (path.equals("/orders") && method.equals("POST")) {
            createOrder(ex);
        } else if (parts.length == 4 && parts[1].equals("orders") && parts[3].equals("events") && method.equals("GET")) {
            TrackedOrder order = ORDERS.get(parts[2]);
            if (order == null) Http.send(ex, 404, Map.of("error", "Unknown order " + parts[2]));
            else stream(ex, order);
        } else Http.send(ex, 404, Map.of("error", "Not found"));
    }

    /**
     * Return the ID promptly while the simulated kitchen works asynchronously.
     */
    static void createOrder(HttpExchange ex) throws IOException {
        String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        long stepMs = 3000;
        if (!raw.isBlank() && Json.parse(raw) instanceof Map<?, ?> m && m.get("stepMs") instanceof Number n) stepMs = n.longValue();
        TrackedOrder order = new TrackedOrder("ord_" + SEQ.incrementAndGet());
        ORDERS.put(order.id, order);
        scheduleNextStep(order, stepMs);
        Http.send(ex, 201, Map.of("orderId", order.id));
    }

    /**
     * Schedule the next transition rather than sleeping on a request thread.
     */
    static void scheduleNextStep(TrackedOrder order, long stepMs) {
        long delay = (long)(stepMs * ThreadLocalRandom.current().nextDouble(0.5, 1.5));
        KITCHEN.schedule(() -> {
            order.advance();
            if (!order.isDone()) scheduleNextStep(order, stepMs);
        }, delay, TimeUnit.MILLISECONDS);
    }

    /**
     * Encode the SSE id, event and data fields, end with a blank line, then flush immediately.
     */
    static void writeEvent(OutputStream os, int id, String event, String data) throws IOException {
        String frame = "id: " + id + "\nevent: " + event + "\ndata: " + data + "\n\n";
        os.write(frame.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    /**
     * Honor the client cursor, copy unseen history under lock, release before writing, and send
     * keep-alives when idle. Return 204 if the final event was already received.
     */
    static void stream(HttpExchange ex, TrackedOrder order) throws IOException {
        String cursor = ex.getRequestHeaders().getFirst("Last-Event-ID");
        if (cursor == null || cursor.isBlank()) cursor = Http.query(ex).getOrDefault("lastEventId", "0");
        int lastSent;
        try {
            lastSent = Integer.parseInt(cursor);
            if (lastSent < 0) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            throw new Http.BadRequest("invalid Last-Event-ID");
        }
        boolean finished;
        order.lock.lock();
        try {
            finished = order.isDone() && lastSent >= order.history.size();
        } finally {
            order.lock.unlock();
        }
        if (finished) {
            Http.send(ex, 204, null);
            return;
        }
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        try (OutputStream os = ex.getResponseBody()) {
            while (true) {
                List<Map<String, Object>> batch;
                order.lock.lock();
                try {
                    long left = TimeUnit.SECONDS.toNanos(15);
                    while (order.history.size() <= lastSent && !order.isDone() && left > 0) left = order.changed.awaitNanos(left);
                    int size = order.history.size();
                    batch = lastSent < size ? new ArrayList<>(order.history.subList(lastSent, size)) : List.of();
                    finished = order.isDone();
                } finally {
                    order.lock.unlock();
                }
                for (var entry : batch) {
                    lastSent = ((Number) entry.get("version")).intValue();
                    writeEvent(os, lastSent, "status", Json.write(entry));
                }
                if (finished) return;
                if (batch.isEmpty()) {
                    os.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException disconnected) {
            /* browser left */
        } finally {
            ex.close();
        }
    }
}
final class TrackerPage {
    static final String HTML = """
        <!doctype html><html><meta charset="utf-8"><title>QuickBite Live Tracker</title>
        <style>body{font:16px system-ui;max-width:650px;margin:40px auto}button{padding:10px}pre{background:#eee;padding:15px}</style>
        <h1>QuickBite Live Tracker</h1><button id="place">Place order</button><button id="drop">Simulate network drop</button><p id="state">Idle</p><ol id="timeline"></ol><pre id="raw"></pre>
        <script>let es,orderId,lastId=0;const $=id=>document.getElementById(id);
        function connect(){es=new EventSource(`/orders/${orderId}/events?lastEventId=${lastId}`);es.onopen=()=>$('state').textContent='Connected';es.onerror=()=>$('state').textContent='Reconnecting';es.addEventListener('status',e=>{lastId=Number(e.lastEventId);const d=JSON.parse(e.data);const li=document.createElement('li');li.textContent=d.status+' (v'+d.version+')';$('timeline').appendChild(li);$('raw').textContent+=e.data+'\\n';if(d.status==='DELIVERED'){es.close();$('state').textContent='Done';}});}
        $('place').onclick=async()=>{if(es)es.close();lastId=0;$('timeline').replaceChildren();$('raw').textContent='';orderId=(await(await fetch('/orders',{method:'POST',body:'{"stepMs":3000}'})).json()).orderId;connect();};$('drop').onclick=()=>{if(es){es.close();$('state').textContent='Offline';setTimeout(connect,5000);}};
        </script></html>
        """;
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
