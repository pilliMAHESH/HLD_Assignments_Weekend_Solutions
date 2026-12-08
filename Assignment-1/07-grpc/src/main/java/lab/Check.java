package lab;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import lab.grpc.DeliveryServiceGrpc;
import lab.grpc.EtaRequest;
import lab.grpc.RiderLocation;
import lab.grpc.RouteSummary;
import lab.grpc.TrackRequest;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Additional integration driver. Start DeliveryServer in a separate terminal. */
public class Check {
    static int passed, failed;

    public static void main(String[] args) throws Exception {
        ManagedChannel channel = ManagedChannelBuilder.forAddress("localhost", 9090)
                .usePlaintext().build();
        try {
            var stub = DeliveryServiceGrpc.newBlockingStub(channel);
            test("Unary ETA returns 10 minutes for ord_1", () -> {
                var reply = stub.withDeadlineAfter(3, TimeUnit.SECONDS)
                        .getEta(EtaRequest.newBuilder().setOrderId("ord_1").build());
                expect(reply.getMinutes() == 10 && reply.getRiderName().equals("Ravi"), reply.toString());
            });
            test("Unknown order returns NOT_FOUND", () -> {
                try {
                    stub.withDeadlineAfter(3, TimeUnit.SECONDS)
                            .getEta(EtaRequest.newBuilder().setOrderId("ord_999").build());
                    throw new AssertionError("missing NOT_FOUND");
                } catch (StatusRuntimeException ex) {
                    expect(ex.getStatus().getCode() == Status.Code.NOT_FOUND, ex.toString());
                }
            });
            test("Server stream sends six updates and ends at zero meters", () -> {
                var stream = stub.withDeadlineAfter(10, TimeUnit.SECONDS)
                        .trackRider(TrackRequest.newBuilder().setOrderId("ord_1").build());
                int count = 0, previous = Integer.MAX_VALUE;
                while (stream.hasNext()) {
                    int distance = stream.next().getMetersLeft();
                    expect(distance <= previous, "distance increased");
                    previous = distance;
                    count++;
                }
                expect(count == 6 && previous == 0, "count=" + count + ", remaining=" + previous);
            });
            test("Short deadline cancels streaming", () -> {
                try {
                    var stream = stub.withDeadlineAfter(1, TimeUnit.SECONDS)
                            .trackRider(TrackRequest.newBuilder().setOrderId("ord_2").build());
                    while (stream.hasNext()) stream.next();
                    throw new AssertionError("expected deadline failure");
                } catch (StatusRuntimeException ex) {
                    expect(ex.getStatus().getCode() == Status.Code.DEADLINE_EXCEEDED, ex.toString());
                }
            });
            test("Client streaming aggregates GPS points", () -> {
                CompletableFuture<RouteSummary> result = new CompletableFuture<>();
                var uploader = DeliveryServiceGrpc.newStub(channel).withDeadlineAfter(5, TimeUnit.SECONDS)
                        .uploadRoute(new StreamObserver<RouteSummary>() {
                            public void onNext(RouteSummary value) { result.complete(value); }
                            public void onError(Throwable ex) { result.completeExceptionally(ex); }
                            public void onCompleted() { }
                        });
                for (int i = 0; i < 3; i++) {
                    uploader.onNext(RiderLocation.newBuilder().setOrderId("ord_1")
                            .setLat(12.9352 + i * 0.001).setLng(77.6245 + i * 0.001).build());
                }
                uploader.onCompleted();
                var reply = result.get(6, TimeUnit.SECONDS);
                expect(reply.getPoints() == 3 && reply.getTotalKm() > 0, reply.toString());
            });
        } finally {
            channel.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
        }
        System.out.printf("%n%d passed, %d failed%n", passed, failed);
        if (failed > 0) System.exit(1);
    }

    interface Test { void run() throws Exception; }

    static void test(String label, Test test) {
        try {
            test.run();
            passed++;
            System.out.println("[PASS] " + label);
        } catch (Throwable ex) {
            failed++;
            System.out.println("[FAIL] " + label + ": " + ex);
        }
    }

    static void expect(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
