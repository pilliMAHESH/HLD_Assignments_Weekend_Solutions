import java.util.Map;

final class LiveUpdates {

    /**
     * A channel per order keeps unrelated status updates isolated.
     */
    static String channel(String orderId) {
        return "order:" + orderId + ":status";
    }
    interface Listener {
        boolean onMessage(String json);
        boolean onIdle();
    }

    /**
     * Publish transient JSON status; subscribers currently connected receive it, but no replay is
     * stored.
     */
    static long publish(String orderId, String status) {
        return Redis.num("PUBLISH", channel(orderId), Json.write(Map.of("orderId", orderId, "status", status, "at",
            System.currentTimeMillis())));
    }

    /**
     * Own a dedicated subscription, notify the SSE listener on messages or idle timeouts, and
     * close on disconnect or delivery.
     */
    static void listen(String orderId, Listener listener) {
        try (Redis.Subscription sub = Redis.subscribe(channel(orderId))) {
            while (true) {
                String msg = sub.next(15000);
                if (msg == null) {
                    if (!listener.onIdle()) return;
                } else if (!listener.onMessage(msg) || msg.contains("\"DELIVERED\"")) return;
            }
        }
    }

    private LiveUpdates() {
    }
}
