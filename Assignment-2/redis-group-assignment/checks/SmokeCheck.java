import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Independent smoke checker; run against a disposable Redis 7 lab instance. */
public class SmokeCheck {
    static final String ID = "smoke-" + UUID.randomUUID();
    static int passed, failed;

    static void check(String name, Runnable test) {
        try {
            test.run();
            passed++;
            System.out.println("PASS " + name);
        } catch (Throwable e) {
            failed++;
            System.out.println("FAIL " + name + ": " + e);
        }
    }

    static void expect(boolean ok) {
        if (!ok) throw new AssertionError("condition was false");
    }

    public static void main(String[] args) {
        String track = args.length == 0 ? "" : args[0].toUpperCase(Locale.ROOT);
        System.out.println("Redis: " + Redis.str("PING"));
        if (track.isEmpty() || track.equals("A")) {
            check("A1 cache miss, hit, invalidation", () -> {
                Redis.call("DEL", MenuCache.key("r1"));
                expect(!MenuCache.getMenu("r1").hit());
                expect(MenuCache.getMenu("r1").hit());
                expect(MenuCache.updatePrice("r1", "masala-dosa", 129));
                expect(!MenuCache.getMenu("r1").hit());
            });
            check("A2 cart increments, deletion and TTL", () -> {
                expect(Cart.addItem(ID, "masala-dosa", 2) == 2);
                expect(Cart.addItem(ID, "masala-dosa", 1) == 3);
                expect(Cart.items(ID).get("masala-dosa") == 3);
                expect(Redis.num("TTL", Cart.key(ID)) > 0);
                expect(Cart.addItem(ID, "masala-dosa",-3) == 0);
                expect(Cart.items(ID).isEmpty());
                Cart.clear(ID);
            });
        }
        if (track.isEmpty() || track.equals("B")) {
            check("B1 fixed-window limit", () -> {
                for (int i = 0; i < 5; i++) expect(RateLimiter.fixedWindow(ID, 5, 3600).allowed());
                expect(!RateLimiter.fixedWindow(ID, 5, 3600).allowed());
            });
            check("B1 sliding-window limit", () -> {
                for (int i = 0; i < 5; i++) expect(RateLimiter.slidingWindow(ID, 5, 60000).allowed());
                expect(!RateLimiter.slidingWindow(ID, 5, 60000).allowed());
            });
            check("B2 OTP, cooldown, verify, logout", () -> {
                String code = OtpAuth.requestOtp(ID);
                try {
                    OtpAuth.requestOtp(ID);
                    throw new AssertionError("resend accepted");
                } catch (Http.ApiError e) {
                    expect(e.status == 429);
                }
                var r = OtpAuth.verifyOtp(ID, code);
                expect(r.status().equals("OK"));
                expect(OtpAuth.session(r.token()).get("phone").equals(ID));
                expect(OtpAuth.logout(r.token()));
                expect(OtpAuth.session(r.token()) == null);
            });
        }
        if (track.isEmpty() || track.equals("C")) {
            check("C1 concurrent flash sale cannot oversell", () -> {
                FlashSale.start(ID, 20);
                AtomicInteger wins = new AtomicInteger();
                try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
                    for (int i = 0; i < 100; i++) {
                        String user = "u" + i;
                        exec.submit(() -> {
                            if (FlashSale.buy(ID, user).equals("OK")) wins.incrementAndGet();
                        });
                    }
                }
                expect(wins.get() == 20);
                expect(FlashSale.remaining(ID) == 0);
                expect(FlashSale.buyerCount(ID) == 20);
                Redis.call("DEL", FlashSale.stockKey(ID), FlashSale.buyersKey(ID));
            });
            check("C2 token-owned lock and rider assignment", () -> {
                String token = RiderLock.tryLock(ID, 5000);
                expect(token != null);
                expect(RiderLock.tryLock(ID, 5000) == null);
                expect(!RiderLock.unlock(ID, "wrong"));
                expect(RiderLock.unlock(ID, token));
                expect(ID.equals(RiderLock.assignRider("ord_smoke", List.of(ID))));
                expect(RiderLock.assignRider("other", List.of(ID)) == null);
                RiderLock.release(ID);
            });
        }
        if (track.isEmpty() || track.equals("D")) {
            check("D1 ranking", () -> {
                String b = "lb:" + ID;
                Leaderboard.recordOrder(b, "r1");
                Leaderboard.recordOrder(b, "r2");
                Leaderboard.recordOrder(b, "r2");
                expect(Leaderboard.top(b, 2).getFirst().restaurantId().equals("r2"));
                expect(Leaderboard.rankOf(b, "r1").rank() == 2);
                Redis.call("DEL", b);
            });
            check("D2 rider GEO and offline", () -> {
                NearbyRiders.updateLocation(ID, 12.934, 77.626);
                expect(NearbyRiders.nearby(12.934, 77.626, 1, 100).stream().anyMatch(r -> r.riderId().equals(ID)));
                NearbyRiders.goOffline(ID);
                expect(NearbyRiders.nearby(12.934, 77.626, 1, 100).stream().noneMatch(r -> r.riderId().equals(ID)));
            });
        }
        if (track.isEmpty() || track.equals("E")) {
            check("E1 Pub/Sub", () -> {
                try (var s = Redis.subscribe(LiveUpdates.channel(ID))) {
                    expect(LiveUpdates.publish(ID, "PLACED") >= 1);
                    expect(s.next(1000).contains("PLACED"));
                }
            });
            check("E2 stream, pending recovery and ACK", () -> {
                String stream = "stream:" + ID;
                var p = new OrderPipeline(stream, "smoke");
                p.ensureGroup();
                String id = p.add(Map.of("orderId", ID));
                expect(p.readNew("w1", 1, 1000).getFirst().id().equals(id));
                expect(p.pendingCount() == 1);
                FakeDb.sleep(30);
                expect(p.claimStuck("w2", 10, 1).getFirst().id().equals(id));
                expect(p.ack(id) == 1);
                expect(p.pendingCount() == 0);
                Redis.call("DEL", stream);
            });
            check("I1 unauthenticated checkout rejected", () -> expect(Checkout.checkout(null).status() == 401));
        }
        System.out.printf("Smoke checks: %d passed, %d failed%n", passed, failed);
        if (failed > 0) System.exit(1);
    }
}
