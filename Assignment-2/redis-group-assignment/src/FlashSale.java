import java.util.List;

final class FlashSale {

    static String stockKey(String saleId) {
        return "sale:" + saleId + ":stock";
    }

    static String buyersKey(String saleId) {
        return "sale:" + saleId + ":buyers";
    }

    /**
     * Initialize stock and discard buyers from the previous run; this is a lab-only reset.
     */
    static void start(String saleId, int stock) {
        Redis.call("SET", stockKey(saleId), stock);
        Redis.call("DEL", buyersKey(saleId));
    }
    // Deliberately unsafe baseline for the concurrency experiment.
    static String buyNaive(String saleId, String userId) {
        if (Redis.num("SISMEMBER", buyersKey(saleId), userId) == 1) return "ALREADY_BOUGHT";
        long stock = Long.parseLong(Redis.str("GET", stockKey(saleId)));
        if (stock <= 0) return "SOLD_OUT";
        FakeDb.sleep(1);
        Redis.call("SET", stockKey(saleId), stock - 1);
        Redis.call("SADD", buyersKey(saleId), userId);
        return "OK";
    }
    static final String BUY_LUA = """
            if redis.call('SISMEMBER',KEYS[2],ARGV[1])==1 then return 'ALREADY_BOUGHT' end
            local stock=tonumber(redis.call('GET',KEYS[1]) or '0')
            if stock<=0 then return 'SOLD_OUT' end
            redis.call('DECR',KEYS[1])
            redis.call('SADD',KEYS[2],ARGV[1])
            return 'OK'
            """;

    /**
     * Perform membership check, stock check, decrement and buyer insert atomically in one script.
     */
    static String buy(String saleId, String userId) {
        return (String) Redis.eval(BUY_LUA, List.of(stockKey(saleId), buyersKey(saleId)), userId);
    }

    /**
     * Read the counter without mutating it.
     */
    static long remaining(String saleId) {
        String s = Redis.str("GET", stockKey(saleId));
        return s == null ? 0 : Long.parseLong(s);
    }

    /**
     * Count unique successful buyers using SCARD.
     */
    static long buyerCount(String saleId) {
        return Redis.num("SCARD", buyersKey(saleId));
    }

    private FlashSale() {
    }
}
