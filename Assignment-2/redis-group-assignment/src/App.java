import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;

/** QuickBite's stateless HTTP API and SSE bridge. */
public class App {
    static final int PORT = Integer.parseInt(Optional.ofNullable(System.getenv("PORT")).orElse("8080"));

    /**
     * Initialize Redis, start the rider simulator and expose the stateless HTTP API.
     */
    public static void main(String[] args) throws IOException {
        System.out.println("Redis: " + Redis.str("PING") + " from " + Redis.host() + ":" + Redis.port());
        OrderPipeline.MAIN.ensureGroup();
        startRiderSimulator();
        System.setProperty("sun.net.httpserver.nodelay", "true");
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/", Http.safe(App::route));
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        System.out.println("QuickBite API on http://localhost:" + PORT);
    }

    /**
     * Map methods and paths to independently implemented Redis features.
     */
    static void route(HttpExchange ex) throws IOException {
        String m = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        String[] p = path.split("/");
        Map<String, String> q = Http.query(ex);
        if (path.equals("/") && m.equals("GET")) {
            sendText(ex, 200, "text/html; charset=utf-8", DemoPage.HTML);
            return;
        }
        if (p.length == 4 && p[1].equals("restaurants") && p[3].equals("menu") && m.equals("GET")) {
            long t = System.nanoTime();
            MenuCache.Result r = MenuCache.getMenuProtected(p[2]);
            if (r == null) {
                Http.send(ex, 404, Map.of("error", "No restaurant " + p[2]));
                return;
            }
            ex.getResponseHeaders().set("X-Cache", r.hit() ? "HIT" : "MISS");
            ex.getResponseHeaders().set("X-Time-Ms", String.valueOf((System.nanoTime() - t) / 1_000_000));
            sendText(ex, 200, "application/json", r.json());
            return;
        }
        if (p.length == 5 && p[1].equals("restaurants") && p[3].equals("menu") && m.equals("PUT")) {
            int price = ((Number) Http.body(ex).get("price")).intValue();
            if (price < 0) throw new Http.BadRequest("price must be nonnegative");
            boolean ok = MenuCache.updatePrice(p[2], p[4], price);
            Http.send(ex, ok ? 200 : 404, Map.of("updated", ok));
            return;
        }
        if (p.length >= 3 && p[1].equals("cart")) {
            String user = p[2];
            if (p.length == 4 && p[3].equals("items") && m.equals("POST")) {
                Map<String, Object> b = Http.body(ex);
                Cart.addItem(user, (String) b.get("itemId"), ((Number) b.getOrDefault("qty", 1L)).intValue());
                Http.send(ex, 200, Cart.view(user));
            } else if (m.equals("GET")) Http.send(ex, 200, Cart.view(user));
            else if (m.equals("DELETE")) {
                Cart.clear(user);
                Http.send(ex, 204, null);
            } else Http.methodNotAllowed(ex, "GET, POST, DELETE");
            return;
        }
        if (path.equals("/auth/otp") && m.equals("POST")) {
            String phone = (String) Http.body(ex).get("phone");
            if (phone == null || phone.isBlank()) throw new Http.BadRequest("phone is required");
            String code = OtpAuth.requestOtp(phone);
            Http.send(ex, 200, Map.of("sent", true, "devCode", code));
            return;
        }
        if (path.equals("/auth/verify") && m.equals("POST")) {
            Map<String, Object> b = Http.body(ex);
            var r = OtpAuth.verifyOtp((String) b.get("phone"), (String) b.get("code"));
            int status = switch (r.status()) {
                case "OK" -> 200;
                case "LOCKED" -> 423;
                default -> 401;
            };
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", r.status());
            if (r.token() != null) body.put("token", r.token());
            Http.send(ex, status, body);
            return;
        }
        if (path.equals("/auth/me") && m.equals("GET")) {
            var s = OtpAuth.session(bearer(ex));
            if (s == null) Http.send(ex, 401, Map.of("error", "Not logged in"));
            else Http.send(ex, 200, s);
            return;
        }
        if (path.equals("/auth/logout") && m.equals("POST")) {
            Http.send(ex, 200, Map.of("loggedOut", OtpAuth.logout(bearer(ex))));
            return;
        }
        if (path.equals("/ratelimit-demo") && m.equals("POST")) {
            String user = q.getOrDefault("user", "demo");
            var d = "fixed".equals(q.get("algo")) ? RateLimiter.fixedWindow(user, RateLimiter.LIMIT, RateLimiter.WINDOW_SECONDS) : RateLimiter.check(user);
            ex.getResponseHeaders().set("X-RateLimit-Remaining", String.valueOf(d.remaining()));
            if (!d.allowed()) ex.getResponseHeaders().set("Retry-After", String.valueOf(d.retryAfterSeconds()));
            Http.send(ex, d.allowed() ? 200 : 429, d);
            return;
        }
        if (p.length >= 3 && p[1].equals("sales")) {
            String sale = p[2];
            if (p.length == 4 && p[3].equals("start") && m.equals("POST")) {
                int stock = ((Number) Http.body(ex).getOrDefault("stock", 100L)).intValue();
                if (stock < 0) throw new Http.BadRequest("stock must be nonnegative");
                FlashSale.start(sale, stock);
            } else if (p.length == 4 && p[3].equals("buy") && m.equals("POST")) {
                String user = (String) Http.body(ex).get("userId");
                String result = "naive".equals(q.get("mode")) ? FlashSale.buyNaive(sale, user) : FlashSale.buy(sale,
                    user);
                Http.send(ex, result.equals("OK") ? 200 : 409, Map.of("result", result));
                return;
            }
            Http.send(ex, 200, Map.of("saleId", sale, "remaining", FlashSale.remaining(sale), "buyers", FlashSale.buyerCount(sale)));
            return;
        }
        if (p.length >= 2 && p[1].equals("leaderboard") && m.equals("GET")) {
            String board = Leaderboard.thisWeek();
            if (p.length == 3) {
                var e = Leaderboard.rankOf(board, p[2]);
                if (e == null) Http.send(ex, 404, Map.of("error", "No orders this week for " + p[2]));
                else Http.send(ex, 200, e);
            } else Http.send(ex, 200, Map.of("board", board, "top", Leaderboard.top(board, Integer.parseInt(q.getOrDefault("top",
                "10")))));
            return;
        }
        if (p.length == 4 && p[1].equals("riders") && p[3].equals("location") && m.equals("POST")) {
            var b = Http.body(ex);
            NearbyRiders.updateLocation(p[2], ((Number) b.get("lat")).doubleValue(), ((Number) b.get("lng")).doubleValue());
            Http.send(ex, 200, Map.of("ok", true));
            return;
        }
        if (path.equals("/riders/nearby") && m.equals("GET")) {
            Http.send(ex, 200, NearbyRiders.nearby(Double.parseDouble(q.get("lat")), Double.parseDouble(q.get("lng")),
                Double.parseDouble(q.getOrDefault("km", "5")), Integer.parseInt(q.getOrDefault("limit", "5"))));
            return;
        }
        if (path.equals("/checkout") && m.equals("POST")) {
            var r = Checkout.checkout(bearer(ex));
            Http.send(ex, r.status(), r.body());
            return;
        }
        if (p.length == 4 && p[1].equals("orders") && p[3].equals("live") && m.equals("GET")) {
            streamLive(ex, p[2]);
            return;
        }
        Http.send(ex, 404, Map.of("error", "No route for " + m + " " + path));
    }

    /**
     * Adapt the Redis subscription listener to a chunked SSE response.
     */
    static void streamLive(HttpExchange ex, String orderId) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, 0);
        try (OutputStream os = ex.getResponseBody()) {
            LiveUpdates.listen(orderId, new LiveUpdates.Listener() {
                public boolean onMessage(String json) {
                    return write(os, "event: status\ndata: " + json + "\n\n");
                }
                public boolean onIdle() {
                    return write(os, ": keep-alive\n\n");
                }
            });
        }
    }

    static boolean write(OutputStream os, String s) {
        try {
            os.write(s.getBytes(StandardCharsets.UTF_8));
            os.flush();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    static String bearer(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Authorization");
        return h != null && h.startsWith("Bearer ") ? h.substring(7).trim() : null;
    }

    static void sendText(HttpExchange ex, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    /**
     * Refresh demo rider positions and heartbeat TTLs periodically.
     */
    static void startRiderSimulator() {
        Thread.startVirtualThread(() -> {
            while (true) {
                try {
                    for (var e : FakeDb.RIDER_START.entrySet()) {
                        double jitter = ThreadLocalRandom.current().nextDouble(-.002,.002);
                        NearbyRiders.updateLocation(e.getKey(), e.getValue()[0] + jitter, e.getValue()[1] + jitter);
                    }
                } catch (RuntimeException e) {
                    System.out.println("Rider simulator: " + e.getMessage());
                }
                FakeDb.sleep(10000);
            }
        });
    }
}
