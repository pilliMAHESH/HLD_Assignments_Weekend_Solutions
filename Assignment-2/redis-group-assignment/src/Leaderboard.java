import java.time.LocalDate;
import java.time.temporal.IsoFields;
import java.util.*;

final class Leaderboard {
    record Entry(long rank, String restaurantId, String name, long orders) {
    }
    static final int KEEP_DAYS = 8;

    /**
     * Use ISO week-based year and week number for a board that changes automatically each week.
     */
    static String thisWeek() {
        LocalDate d = LocalDate.now();
        return "lb:restaurants:" + d.get(IsoFields.WEEK_BASED_YEAR) + "-W" + d.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR);
    }

    /**
     * Increment a restaurant score instead of rescanning orders, and expire old boards.
     */
    static long recordOrder(String board, String restaurantId) {
        String score = Redis.str("ZINCRBY", board, 1, restaurantId);
        Redis.call("EXPIRE", board, KEEP_DAYS * 86400);
        return (long) Double.parseDouble(score);
    }

    /**
     * Retrieve highest scores and convert alternating member/score pairs into one-based ranks.
     */
    static List<Entry> top(String board, int n) {
        if (n <= 0) return List.of();
        List<Object> rows = Redis.list("ZREVRANGE", board, 0, n - 1, "WITHSCORES");
        List<Entry> out = new ArrayList<>();
        for (int i = 0; i < rows.size(); i += 2) {
            String id = rows.get(i).toString();
            out.add(new Entry(i / 2 + 1, id, FakeDb.restaurantName(id), (long) Double.parseDouble(rows.get(i + 1).toString())));
        }
        return out;
    }

    /**
     * Combine reverse rank and score; return null for an unranked restaurant.
     */
    static Entry rankOf(String board, String restaurantId) {
        Object rank = Redis.call("ZREVRANK", board, restaurantId);
        if (rank == null) return null;
        String score = Redis.str("ZSCORE", board, restaurantId);
        return score == null ? null : new Entry((Long) rank + 1, restaurantId, FakeDb.restaurantName(restaurantId),
        (long) Double.parseDouble(score));
    }

    private Leaderboard() {
    }
}
