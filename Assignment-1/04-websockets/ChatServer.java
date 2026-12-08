import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class ChatServer {
    static final int PORT = 8084;
    static final String WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    static final class Client {
        final String user, room;
        private final OutputStream out;
        Client(String user, String room, OutputStream out) {
            this.user = user;
            this.room = room;
            this.out = out;
        }

        /**
         * Serialize writes per connection to avoid overlapping frame bytes.
         */
        synchronized void send(String text) throws IOException {
            Ws.writeFrame(out, Ws.TEXT, text.getBytes(StandardCharsets.UTF_8));
        }
        synchronized void sendRaw(int opcode, byte[] payload) throws IOException {
            Ws.writeFrame(out, opcode, payload);
        }

        public String toString() {
            return user + "@" + room;
        }
    }
    static final Map<String, Set<Client>> ROOMS = new ConcurrentHashMap<>();

    /**
     * Accept raw TCP sockets and process each connection on its own virtual thread.
     */
    public static void main(String[] args) throws IOException {
        try (ServerSocket server = new ServerSocket(PORT)) {
            System.out.println("Chat server on http://localhost:" + PORT);
            while (true) {
                Socket socket = server.accept();
                socket.setTcpNoDelay(true);
                Thread.startVirtualThread(() -> handle(socket));
            }
        }
    }

    /**
     * Compute the RFC 6455 handshake proof from the client key and fixed GUID; this is not
     * authentication.
     */
    static String acceptKey(String secWebSocketKey) throws Exception {
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((secWebSocketKey + WEBSOCKET_GUID).getBytes(StandardCharsets.US_ASCII)));
    }

    /**
     * Atomically create or update room membership before announcing the join.
     */
    static void onOpen(Client c) {
        ROOMS.compute(c.room, (room, members) -> {
            if (members == null) members = ConcurrentHashMap.newKeySet();
            members.add(c);
            return members;
        });
        broadcast(c.room, system(c.room, c.user + " joined"), null);
    }

    /**
     * Route chat messages to the room, typing notifications to peers only, and errors to the
     * sender.
     */
    static void onMessage(Client c, String text) throws IOException {
        Object parsed = Json.parse(text);
        if (parsed instanceof Map<?, ?> m) {
            if ("message".equals(m.get("type"))) {
                if (m.get("text") instanceof String message && !message.isBlank()) broadcast(c.room, Map.of("type",
                    "message", "from", c.user, "text", message, "at", System.currentTimeMillis()), null);
                return;
            }
            if ("typing".equals(m.get("type"))) {
                broadcast(c.room, Map.of("type", "typing", "from", c.user), c);
                return;
            }
        }
        c.send(Json.write(Map.of("type", "error", "text", "unknown message type")));
    }

    /**
     * Remove the disconnected peer and prune an empty room before announcing departure.
     */
    static void onClose(Client c) {
        ROOMS.computeIfPresent(c.room, (room, members) -> {
            members.remove(c);
            return members.isEmpty() ? null : members;
        });
        broadcast(c.room, system(c.room, c.user + " left"), c);
    }

    /**
     * Serialize once and send only to the selected room, optionally excluding the sender.
     */
    static void broadcast(String room, Map<String, Object> msg, Client except) {
        String json = Json.write(msg);
        for (Client other : ROOMS.getOrDefault(room, Set.of())) {
            if (other == except) continue;
            try {
                other.send(json);
            } catch (IOException e) {
                System.out.println("Could not reach " + other);
            }
        }
    }

    /**
     * Include a sorted snapshot of online users in presence notifications.
     */
    static Map<String, Object> system(String room, String text) {
        return Map.of("type", "system", "text", text, "online", ROOMS.getOrDefault(room, Set.of()).stream().map(x -> x.user).sorted().toList());
    }

    /**
     * Perform the HTTP upgrade, then read frames until close or disconnect. Cleanup runs in
     * finally.
     */
    static void handle(Socket socket) {
        Client client = null;
        try (socket) {
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            var req = RawHttp.read(in);
            if (req == null) return;
            if (req.path().equals("/")) {
                RawHttp.respond(out, 200, "text/html; charset=utf-8", ChatPage.HTML);
                return;
            }
            if (!req.path().equals("/chat")) {
                RawHttp.respond(out, 404, "text/plain", "Not found");
                return;
            }
            String key = req.headers().get("sec-websocket-key");
            if (!"websocket".equalsIgnoreCase(req.headers().get("upgrade")) || key == null) {
                RawHttp.respond(out, 400, "text/plain", "Need WebSocket upgrade");
                return;
            }
            String user = req.query().get("user"), room = req.query().get("order");
            if (user == null || user.isBlank() || room == null || room.isBlank()) {
                RawHttp.respond(out, 400, "text/plain", "Need order and user");
                return;
            }
            String accept;
            try {
                accept = acceptKey(key);
            } catch (Exception e) {
                RawHttp.respond(out, 400, "text/plain", "Bad handshake");
                return;
            }
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            client = new Client(user.trim(), room.trim(), out);
            onOpen(client);
            while (true) {
                Ws.Frame f = Ws.readFrame(in);
                if (f == null) break;
                switch (f.opcode()) {
                    case Ws.TEXT -> onMessage(client, new String(f.payload(), StandardCharsets.UTF_8));
                    case Ws.PING -> client.sendRaw(Ws.PONG, f.payload());
                    case Ws.CLOSE -> {
                        client.sendRaw(Ws.CLOSE, f.payload());
                        return;
                    }
                    default -> {
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            System.out.println("Connection closed: " + e);
        } finally {
            if (client != null) onClose(client);
        }
    }
}
final class Ws {
    static final int CONTINUATION = 0, TEXT = 1, BINARY = 2, CLOSE = 8, PING = 9, PONG = 10;
    record Frame(int opcode, byte[] payload) {
    }

    /**
     * Decode length, masking and fragments at the TCP layer; control frames are recognized
     * separately.
     */
    static Frame readFrame(InputStream in) throws IOException {
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        int messageOpcode =-1;
        while (true) {
            int b0 = in.read(), b1 = in.read();
            if (b0 < 0 || b1 < 0) return null;
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 15;
            boolean masked = (b1 & 128) != 0;
            long len = b1 & 127;
            if (len == 126) len = ((in.read() & 255)<<8) | (in.read() & 255);
            else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) len = (len<<8) | (in.read() & 255);
            }
            if (len < 0 || len > 1_000_000 || message.size() + len > 1_000_000) throw new IOException("frame too large");
            byte[] mask = masked ? in.readNBytes(4) : null;
            byte[] data = in.readNBytes((int) len);
            if (data.length < len || masked && mask.length != 4) return null;
            if (masked) for (int i = 0; i < data.length; i++) data[i]^=mask[i & 3];
            if (opcode >= 8) return new Frame(opcode, data);
            if (messageOpcode == - 1) messageOpcode = opcode;
            message.write(data);
            if (fin) return new Frame(messageOpcode, message.toByteArray());
        }
    }

    /**
     * Encode unmasked server frames, using the correct length prefix, and flush.
     */
    static void writeFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        out.write(128 | opcode);
        int n = payload.length;
        if (n < 126) out.write(n);
        else if (n < 65536) {
            out.write(126);
            out.write(n>>>8);
            out.write(n & 255);
        } else {
            out.write(127);
            for (int i = 7; i >= 0; i--) out.write((int)(((long) n>>>(8 * i)) & 255));
        }
        out.write(payload);
        out.flush();
    }
}
final class RawHttp {
    record Request(String method, String path, Map<String, String> query, Map<String, String> headers) {
    }

    static Request read(InputStream in) throws IOException {
        String requestLine = line(in);
        if (requestLine == null || requestLine.isEmpty()) return null;
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) return null;
        Map<String, String> headers = new HashMap<>();
        for (String h = line(in); h != null && !h.isEmpty(); h = line(in)) {
            int c = h.indexOf(':');
            if (c > 0) headers.put(h.substring(0, c).trim().toLowerCase(Locale.ROOT), h.substring(c + 1).trim());
        }
        String target = parts[1];
        int q = target.indexOf('?');
        Map<String, String> query = new HashMap<>();
        if (q >= 0) for (String pair : target.substring(q + 1).split("&")) {
            String[] kv = pair.split("=", 2);
            query.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
        }
        return new Request(parts[0], q >= 0 ? target.substring(0, q) : target, query, headers);
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) != - 1) {
            if (c == '\n') return b.toString();
            if (c != '\r') b.append((char) c);
        }
        return b.length() == 0 ? null : b.toString();
    }

    static void respond(OutputStream out, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason = switch (status) {
            case 200 -> "OK";
            case 400 -> "Bad Request";
            case 404 -> "Not Found";
            default -> "Error";
        };
        out.write(("HTTP/1.1 " + status + " " + reason + "\r\nContent-Type: " + type + "\r\nContent-Length: " + bytes.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }
}
final class ChatPage {
    static final String HTML = """
        <!doctype html><meta charset="utf-8"><title>QuickBite Chat</title><style>body{font:16px system-ui;max-width:600px;margin:40px auto}input,button{padding:8px}pre{background:#eee;padding:12px;white-space:pre-wrap}</style>
        <h1>QuickBite Rider Chat</h1><input id="order" value="ord_42"><input id="user" placeholder="Your name"><button id="join">Join</button><pre id="log"></pre><input id="msg" placeholder="Message"><button id="send">Send</button><script>
        let ws;const $=id=>document.getElementById(id);$('join').onclick=()=>{if(ws)ws.close();ws=new WebSocket(`ws://${location.host}/chat?order=${encodeURIComponent($('order').value)}&user=${encodeURIComponent($('user').value)}`);ws.onmessage=e=>{$('log').textContent+=e.data+'\\n';};};$('send').onclick=()=>{if(ws?.readyState===1){ws.send(JSON.stringify({type:'message',text:$('msg').value}));$('msg').value='';}};$('msg').oninput=()=>{if(ws?.readyState===1)ws.send(JSON.stringify({type:'typing'}));};$('msg').onkeydown=e=>{if(e.key==='Enter')$('send').click();};</script>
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

    /**
     * Serialize writes per connection to avoid overlapping frame bytes.
     */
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
