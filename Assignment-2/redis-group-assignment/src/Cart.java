import java.util.*;

final class Cart {
    static final int TTL_SECONDS = 30 * 60;

    /**
     * Each user gets a separate hash; fields are item IDs.
     */
    static String key(String userId) {
        return "cart:" + userId;
    }

    /**
     * Validate input and atomically increment quantity, remove nonpositive fields and refresh the
     * cart TTL in one Lua script.
     */
    static long addItem(String userId, String itemId, int qty) {
        if (FakeDb.priceOf(itemId) == null || qty == 0) throw new IllegalArgumentException("unknown item or zero quantity");
        return (Long) Redis.eval("""
                local q = redis.call('HINCRBY', KEYS[1], ARGV[1], ARGV[2])
                if q <= 0 then
                    redis.call('HDEL', KEYS[1], ARGV[1])
                    q = 0
                end
                redis.call('EXPIRE', KEYS[1], ARGV[3])
                return q
                """,
            List.of(key(userId)), itemId, qty, TTL_SECONDS);
    }

    /**
     * Convert Redis HGETALL alternating fields and values to a Java map.
     */
    static Map<String, Integer> items(String userId) {
        List<Object> kv = Redis.list("HGETALL", key(userId));
        Map<String, Integer> out = new LinkedHashMap<>();
        for (int i = 0; i < kv.size(); i += 2) out.put((String) kv.get(i), Integer.parseInt(kv.get(i + 1).toString()));
        return out;
    }

    /**
     * Delete the whole cart in one Redis command.
     */
    static void clear(String userId) {
        Redis.call("DEL", key(userId));
    }

    /**
     * Calculate totals using server-side prices and include remaining cart TTL.
     */
    static Map<String, Object> view(String userId) {
        List<Map<String, Object>> lines = new ArrayList<>();
        int total = 0;
        for (var e : items(userId).entrySet()) {
            int price = Optional.ofNullable(FakeDb.priceOf(e.getKey())).orElse(0);
            lines.add(Map.of("itemId", e.getKey(), "qty", e.getValue(), "price", price));
            total += price * e.getValue();
        }
        return Map.of("userId", userId, "items", lines, "total", total, "expiresInSeconds", Redis.num("TTL", key(userId)));
    }

    private Cart() {
    }
}
