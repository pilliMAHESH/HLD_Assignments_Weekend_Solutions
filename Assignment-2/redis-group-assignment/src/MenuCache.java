import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

final class MenuCache {
    static final int TTL_SECONDS = 60, TTL_JITTER_SECONDS = 10;
    record Result(String json, boolean hit) {
    }

    /**
     * Use one predictable key per restaurant.
     */
    static String key(String restaurantId) {
        return "menu:" + restaurantId;
    }

    /**
     * Read Redis first; only a miss queries FakeDb. Jittered expiry spreads simultaneous cache
     * invalidation.
     */
    static Result getMenu(String restaurantId) {
        String key = key(restaurantId);
        String cached = Redis.str("GET", key);
        if (cached != null) return new Result(cached, true);
        var items = FakeDb.getMenu(restaurantId);
        if (items == null) return null;
        String json = Json.write(items);
        Redis.call("SET", key, json, "EX", TTL_SECONDS + ThreadLocalRandom.current().nextInt(TTL_JITTER_SECONDS + 1));
        return new Result(json, false);
    }

    /**
     * Update the source of truth first, then invalidate the cache to avoid serving the previous
     * price.
     */
    static boolean updatePrice(String restaurantId, String itemId, int newPrice) {
        if (!FakeDb.updatePrice(restaurantId, itemId, newPrice)) return false;
        Redis.call("DEL", key(restaurantId));
        return true;
    }

    /**
     * On a miss, acquire a short token-owned lock to reduce stampedes. Waiters retry the cache;
     * release only your own lock.
     */
    static Result getMenuProtected(String restaurantId) {
        String cacheKey = key(restaurantId), lock = "lock:menu:" + restaurantId;
        String token = java.util.UUID.randomUUID().toString();
        for (int i = 0; i < 40; i++) {
            String cached = Redis.str("GET", cacheKey);
            if (cached != null) return new Result(cached, true);
            if ("OK".equals(Redis.str("SET", lock, token, "NX", "PX", 2000))) {
                try {
                    return getMenu(restaurantId);
                } finally {
                    Redis.eval("if redis.call('GET',KEYS[1]) == ARGV[1] then return redis.call('DEL',KEYS[1]) end return 0",
                        List.of(lock), token);
                }
            }
            FakeDb.sleep(50);
        }
        return getMenu(restaurantId);
    }

    private MenuCache() {
    }
}
