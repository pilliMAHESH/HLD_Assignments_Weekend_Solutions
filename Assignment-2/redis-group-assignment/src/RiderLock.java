import java.util.List;
import java.util.UUID;

final class RiderLock {

    static String lockKey(String name) {
        return "lock:" + name;
    }

    /**
     * Acquire an expiring lease using SET NX PX and a unique ownership token.
     */
    static String tryLock(String name, long ttlMs) {
        String token = UUID.randomUUID().toString();
        return "OK".equals(Redis.str("SET", lockKey(name), token, "NX", "PX", ttlMs)) ? token : null;
    }
    static final String UNLOCK_LUA = """
            if redis.call('GET',KEYS[1])==ARGV[1] then return redis.call('DEL',KEYS[1]) end
            return 0
            """;

    /**
     * Compare the token and delete in one Lua script so an expired owner cannot delete a newer
     * lock.
     */
    static boolean unlock(String name, String token) {
        return Long.valueOf(1).equals(Redis.eval(UNLOCK_LUA, List.of(lockKey(name)), token));
    }

    /**
     * Consider nearest candidates in order; protect assignment with a short lease and use SET NX
     * to prevent overwriting an active order.
     */
    static String assignRider(String orderId, List<String> candidates) {
        for (String rider : candidates) {
            String name = "rider:" + rider, token = tryLock(name, 5000);
            if (token == null) continue;
            try {
                if ("OK".equals(Redis.str("SET", "rider:" + rider + ":order", orderId, "NX"))) return rider;
            } finally {
                unlock(name, token);
            }
        }
        return null;
    }

    /**
     * Mark the rider free. Production should verify the order owner before deleting this
     * assignment.
     */
    static void release(String riderId) {
        Redis.call("DEL", "rider:" + riderId + ":order");
    }

    private RiderLock() {
    }
}
