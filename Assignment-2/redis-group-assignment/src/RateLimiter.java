import java.util.List;
import java.util.UUID;

final class RateLimiter {
    static final int LIMIT = 5, WINDOW_SECONDS = 60;
    record Decision(boolean allowed, long remaining, long retryAfterSeconds) {
    }

    /**
     * Use the sliding-window policy for checkout because it prevents boundary bursts.
     */
    static Decision check(String userId) {
        return slidingWindow(userId, LIMIT, WINDOW_SECONDS * 1000L);
    }

    /**
     * Use a time-bucket counter; atomic INCR plus initial EXPIRE avoids an immortal counter after
     * a crash.
     */
    static Decision fixedWindow(String userId, int limit, int windowSeconds) {
        long nowSeconds = System.currentTimeMillis() / 1000;
        String key = "rl:fixed:" + userId + ":" + (nowSeconds / windowSeconds);
        long count = (Long) Redis.eval("""
                local n = redis.call('INCR', KEYS[1])
                if n == 1 then
                    redis.call('EXPIRE', KEYS[1], ARGV[1])
                end
                return n
                """,
            List.of(key), windowSeconds);
        return new Decision(count <= limit, Math.max(0, limit - count), count <= limit ? 0 : windowSeconds - nowSeconds % windowSeconds);
    }
    static final String SLIDING_LUA = """
            local now, window, limit = tonumber(ARGV[1]),tonumber(ARGV[2]),tonumber(ARGV[3])
            redis.call('ZREMRANGEBYSCORE',KEYS[1],'-inf',now-window)
            local n=redis.call('ZCARD',KEYS[1])
            if n<limit then
              redis.call('ZADD',KEYS[1],now,ARGV[4])
              redis.call('PEXPIRE',KEYS[1],window)
              return {1,limit-n-1,0}
            end
            local oldest=redis.call('ZRANGE',KEYS[1],0,0,'WITHSCORES')
            return {0,0,math.max(1,tonumber(oldest[2])+window-now)}
            """;

    /**
     * Remove expired entries, count and admit in one Lua operation. Unique request IDs avoid
     * collisions in one millisecond.
     */
    static Decision slidingWindow(String userId, int limit, long windowMs) {
        String key = "rl:sliding:" + userId;
        long now = System.currentTimeMillis();
        String requestId = now + "-" + UUID.randomUUID().toString();
        var out = (List<?>) Redis.eval(SLIDING_LUA, List.of(key), now, windowMs, limit, requestId);
        return new Decision((Long) out.get(0) == 1L, (Long) out.get(1), ((Long) out.get(2) + 999) / 1000);
    }

    private RateLimiter() {
    }
}
