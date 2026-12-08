package lab;
import io.grpc.*;
import io.grpc.stub.StreamObserver;
import lab.grpc.*;
import java.util.concurrent.*;

public class DeliveryClient {

    /**
     * Reuse a channel for all calls and close it in finally.
     */
    public static void main(String[] args) throws Exception {
        ManagedChannel channel = ManagedChannelBuilder.forAddress("localhost", 9090).usePlaintext().build();
        try {
            var stub = DeliveryServiceGrpc.newBlockingStub(channel);
            System.out.println("=== Unary: GetEta ===");
            unary(stub);
            System.out.println("=== Server streaming: TrackRider ===");
            streaming(stub);
            System.out.println("=== Client streaming: UploadRoute ===");
            clientStreaming(channel);
        } finally {
            channel.shutdown().awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    /**
     * Bound each ETA request with a deadline, compare payload sizes, and report NOT_FOUND.
     */
    static void unary(DeliveryServiceGrpc.DeliveryServiceBlockingStub stub) {
        for (String id : new String[] {
            "ord_1", "ord_999"
        }) {
            try {
                var reply = stub.withDeadlineAfter(2, TimeUnit.SECONDS).getEta(EtaRequest.newBuilder().setOrderId(id).build());
                System.out.printf("%s arrives in %d min%n", reply.getRiderName(), reply.getMinutes());
                String json = "{\"orderId\":\"" + id + "\",\"minutes\":" + reply.getMinutes() + ",\"riderName\":\"" + reply.getRiderName() + "\"}";
                System.out.printf("wire size: protobuf %d bytes vs JSON %d bytes%n", reply.getSerializedSize(), json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            } catch (StatusRuntimeException e) {
                System.out.println(id + " -> " + e.getStatus());
            }
        }
    }

    /**
     * Consume location updates through an iterator and demonstrate deadline cancellation.
     */
    static void streaming(DeliveryServiceGrpc.DeliveryServiceBlockingStub stub) {
        for (String id : new String[] {
            "ord_1", "ord_2"
        }) {
            try {
                var it = stub.withDeadlineAfter(id.equals("ord_1") ? 10 : 1, TimeUnit.SECONDS).trackRider(TrackRequest.newBuilder().setOrderId(id).build());
                while (it.hasNext()) {
                    var loc = it.next();
                    System.out.printf("%5d m left (%.4f, %.4f)%n", loc.getMetersLeft(), loc.getLat(), loc.getLng());
                }
            } catch (StatusRuntimeException e) {
                System.out.println(id + " stream ended with " + e.getStatus().getCode());
            }
        }
    }

    /**
     * Use the async stub to upload many locations and wait for one final response.
     */
    static void clientStreaming(ManagedChannel channel) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        StreamObserver<RiderLocation> upload = DeliveryServiceGrpc.newStub(channel).uploadRoute(new StreamObserver<>() {
            public void onNext(RouteSummary s) {
                System.out.printf("server says: %d points, %.2f km%n", s.getPoints(), s.getTotalKm());
            }
            public void onError(Throwable t) {
                System.out.println(Status.fromThrowable(t));
                done.countDown();
            }
            public void onCompleted() {
                done.countDown();
            }
        });
        for (int i = 0; i < 5; i++) upload.onNext(RiderLocation.newBuilder().setOrderId("ord_1").setLat(12.9352 + i *.003).setLng(77.6245 + i *.003).build());
        upload.onCompleted();
        done.await(5, TimeUnit.SECONDS);
    }
}
