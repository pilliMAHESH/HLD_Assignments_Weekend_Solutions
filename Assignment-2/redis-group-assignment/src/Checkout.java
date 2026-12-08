import java.util.*;

final class Checkout {
    record Response(int status, Map<String, Object> body) {

        static Response error(int status, String msg) {
            return new Response(status, Map.of("error", msg));
        }
    }

    /**
     * Authenticate, rate-limit, validate the cart, compute price, enqueue before clearing the
     * cart, then publish PLACED. The steps are not a distributed transaction.
     */
    static Response checkout(String token) {
        Map<String, String> session = OtpAuth.session(token);
        if (session == null) return Response.error(401, "Please log in");
        String user = session.get("phone");
        var decision = RateLimiter.check(user);
        if (!decision.allowed()) return new Response(429, Map.of("error", "Too many requests", "retryAfterSeconds",
            decision.retryAfterSeconds()));
        Map<String, Integer> items = Cart.items(user);
        if (items.isEmpty()) return Response.error(400, "Cart is empty");
        String restaurant = null;
        int total = 0;
        for (var entry : items.entrySet()) {
            String r = FakeDb.restaurantOf(entry.getKey());
            if (r == null || (restaurant != null && !restaurant.equals(r))) return Response.error(400, "Cart must contain items from one restaurant");
            restaurant = r;
            total += FakeDb.priceOf(entry.getKey()) * entry.getValue();
        }
        String orderId = "ord_" + UUID.randomUUID().toString().substring(0, 8);
        OrderPipeline.MAIN.ensureGroup();
        OrderPipeline.MAIN.add(Map.of("orderId", orderId, "userId", user, "restaurantId", restaurant, "items", Json.write(items),
            "total", String.valueOf(total)));
        Cart.clear(user);
        LiveUpdates.publish(orderId, "PLACED");
        return new Response(202, Map.of("orderId", orderId, "status", "PLACED", "total", total, "live", "/orders/" + orderId + "/live"));
    }

    private Checkout() {
    }
}
