import java.util.List;

final class KitchenWorker {
    static long stepMs = 2000;

    /**
     * Recover abandoned pending work before blocking for new entries; acknowledge only after
     * process succeeds. Crash mode exits without ACK.
     */
    public static void main(String[] args) {
        String name = args.length > 0 ? args[0] : "w1";
        boolean crash = List.of(args).contains("--crash");
        OrderPipeline pipeline = OrderPipeline.MAIN;
        pipeline.ensureGroup();
        System.out.println("Kitchen worker " + name + " started" + (crash ? " [crash mode]" : ""));
        while (true) {
            List<OrderPipeline.Entry> batch = pipeline.claimStuck(name, 15000, 10);
            if (!batch.isEmpty()) System.out.println("[" + name + "] rescued " + batch.size() + " stuck order(s)");
            if (batch.isEmpty()) batch = pipeline.readNew(name, 5, 5000);
            for (var e : batch) {
                if (crash) {
                    System.out.println("Took " + e.fields().get("orderId") + " and CRASHED (no XACK)");
                    System.exit(1);
                }
                try {
                    process(e);
                    pipeline.ack(e.id());
                } catch (RuntimeException ex) {
                    System.out.println("[" + name + "] failed " + e.id() + ": " + ex.getMessage());
                }
            }
        }
    }

    /**
     * Publish status transitions, record leaderboard activity, find and reserve a rider, then
     * release it after delivery. A failure leaves the stream entry pending.
     */
    static void process(OrderPipeline.Entry e) {
        String orderId = e.fields().get("orderId"), restaurant = e.fields().get("restaurantId");
        log(orderId, "ACCEPTED");
        LiveUpdates.publish(orderId, "ACCEPTED");
        Leaderboard.recordOrder(Leaderboard.thisWeek(), restaurant);
        FakeDb.sleep(stepMs);
        log(orderId, "PREPARING");
        LiveUpdates.publish(orderId, "PREPARING");
        FakeDb.sleep(stepMs);
        var loc = FakeDb.RESTAURANT_LOCATION.get(restaurant);
        var ids = NearbyRiders.nearby(loc[0], loc[1], 10, 5).stream().map(NearbyRiders.Nearby::riderId).toList();
        String rider = RiderLock.assignRider(orderId, ids);
        if (rider == null) throw new IllegalStateException("no free rider");
        try {
            log(orderId, "OUT_FOR_DELIVERY");
            LiveUpdates.publish(orderId, "OUT_FOR_DELIVERY");
            FakeDb.sleep(stepMs);
            log(orderId, "DELIVERED");
            LiveUpdates.publish(orderId, "DELIVERED");
        } finally {
            RiderLock.release(rider);
        }
    }

    static void log(String orderId, String msg) {
        System.out.println("[kitchen] " + orderId + " -> " + msg);
    }
}
