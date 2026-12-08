import java.util.*;

final class OrderPipeline {
    record Entry(String id, Map<String, String> fields) {
    }
    static final OrderPipeline MAIN = new OrderPipeline("orders:stream", "kitchen");
    final String stream, group;
    OrderPipeline(String stream, String group) {
        this.stream = stream;
        this.group = group;
    }

    /**
     * Create the stream and consumer group from ID 0; BUSYGROUP means another process already
     * initialized it.
     */
    void ensureGroup() {
        try {
            Redis.call("XGROUP", "CREATE", stream, group, "0", "MKSTREAM");
        } catch (Redis.RedisError e) {
            if (!e.getMessage().startsWith("BUSYGROUP")) throw e;
        }
    }

    /**
     * Append dynamic order fields to a retained stream with a server-generated ID and approximate
     * size cap.
     */
    String add(Map<String, String> fields) {
        List<Object> args = new ArrayList<>(List.of("XADD", stream, "MAXLEN", "~", 100000, "*"));
        fields.forEach((k, v) -> {
            args.add(k);
            args.add(v);
        });
        return Redis.str(args.toArray());
    }

    /**
     * Read undelivered entries for this group with a blocking timeout; parse nested Redis replies.
     */
    List<Entry> readNew(String consumer, int count, long blockMs) {
        return parseRead(Redis.call("XREADGROUP", "GROUP", group, consumer, "COUNT", count, "BLOCK", blockMs, "STREAMS",
            stream, ">"));
    }

    /**
     * Acknowledge only successful processing, removing the entry from the pending list.
     */
    long ack(String id) {
        return Redis.num("XACK", stream, group, id);
    }

    /**
     * Reassign old pending entries to a healthy worker after the minimum idle time.
     */
    @SuppressWarnings("unchecked")
    List<Entry> claimStuck(String consumer, long minIdleMs, int count) {
        List<Object> reply = Redis.list("XAUTOCLAIM", stream, group, consumer, minIdleMs, "0-0", "COUNT", count);
        return parseEntries((List<Object>) reply.get(1));
    }

    /**
     * Read the pending-list summary to observe work delivered but not acknowledged.
     */
    long pendingCount() {
        return (Long) Redis.list("XPENDING", stream, group).get(0);
    }

    /**
     * Handle a timeout as an empty batch; unpack the first stream from the nested response.
     */
    @SuppressWarnings("unchecked")
    static List<Entry> parseRead(Object reply) {
        if (reply == null) return List.of();
        List<Object> streams = (List<Object>) reply;
        List<Object> first = (List<Object>) streams.get(0);
        return parseEntries((List<Object>) first.get(1));
    }

    /**
     * Convert stream IDs and alternating field-value arrays to typed Java entries.
     */
    @SuppressWarnings("unchecked")
    static List<Entry> parseEntries(List<Object> raw) {
        List<Entry> out = new ArrayList<>();
        for (Object o : raw) {
            List<Object> e = (List<Object>) o;
            List<Object> kv = (List<Object>) e.get(1);
            if (kv == null) continue;
            Map<String, String> fields = new LinkedHashMap<>();
            for (int i = 0; i + 1 < kv.size(); i += 2) fields.put((String) kv.get(i), (String) kv.get(i + 1));
            out.add(new Entry((String) e.get(0), fields));
        }
        return out;
    }
}
