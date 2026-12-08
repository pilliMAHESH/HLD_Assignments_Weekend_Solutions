package lab;
import io.grpc.*;
import io.grpc.stub.*;
import lab.grpc.*;
import java.io.IOException;
import java.util.Map;

public class DeliveryServer {
    static final int PORT = 9090;
    record Trip(String riderName, double lat, double lng, int metersLeft) {
    }
    static final Map<String, Trip> TRIPS = Map.of("ord_1", new Trip("Ravi", 12.9352, 77.6245, 2400), "ord_2", new Trip("Imran",
        12.9716, 77.5946, 900));
    static final double METERS_PER_MINUTE = 250;
    static class DeliveryServiceImpl extends DeliveryServiceGrpc.DeliveryServiceImplBase {

        /**
         * For a known trip, send one typed ETA reply and complete; for a missing trip, return
         * NOT_FOUND.
         */
        @Override
        public void getEta(EtaRequest request, StreamObserver<EtaReply> responseObserver) {
            Trip t = TRIPS.get(request.getOrderId());
            if (t == null) {
                responseObserver.onError(Status.NOT_FOUND.withDescription("No trip for " + request.getOrderId()).asRuntimeException());
                return;
            }
            responseObserver.onNext(EtaReply.newBuilder().setOrderId(request.getOrderId()).setRiderName(t.riderName()).setMinutes((int) Math.ceil(t.metersLeft() / METERS_PER_MINUTE)).build());
            responseObserver.onCompleted();
        }

        /**
         * Send six position updates, pausing between each; stop early on client cancellation.
         */
        @Override
        public void trackRider(TrackRequest request, StreamObserver<RiderLocation> responseObserver) {
            Trip t = TRIPS.get(request.getOrderId());
            if (t == null) {
                responseObserver.onError(Status.NOT_FOUND.withDescription("No trip for " + request.getOrderId()).asRuntimeException());
                return;
            }
            var call = (ServerCallStreamObserver<RiderLocation>) responseObserver;
            try {
                for (int i = 0; i <= 5; i++) {
                    if (call.isCancelled()) return;
                    responseObserver.onNext(RiderLocation.newBuilder().setOrderId(request.getOrderId()).setLat(t.lat() + i *.0004).setLng(t.lng() + i *.0004).setMetersLeft(t.metersLeft() * (5 - i) / 5).setTimestampMs(System.currentTimeMillis()).build());
                    if (i < 5) Thread.sleep(500);
                }
                if (!call.isCancelled()) responseObserver.onCompleted();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (!call.isCancelled()) responseObserver.onError(Status.CANCELLED.asRuntimeException());
            }
        }

        /**
         * Maintain per-call aggregation state and emit one summary after all GPS points arrive.
         */
        @Override
        public StreamObserver<RiderLocation> uploadRoute(StreamObserver<RouteSummary> responseObserver) {
            return new StreamObserver<RiderLocation>() {
                RiderLocation previous;
                int points;
                double totalKm;
                public void onNext(RiderLocation point) {
                    if (previous != null) totalKm += km(previous, point);
                    previous = point;
                    points++;
                }
                public void onError(Throwable t) {
                    System.out.println(t);
                }
                public void onCompleted() {
                    responseObserver.onNext(RouteSummary.newBuilder().setPoints(points).setTotalKm(totalKm).build());
                    responseObserver.onCompleted();
                }
            };
        }
    }

    /**
     * Haversine distance estimates route segment length from two latitude/longitude points.
     */
    static double km(RiderLocation a, RiderLocation b) {
        double dLat = Math.toRadians(b.getLat() - a.getLat()), dLng = Math.toRadians(b.getLng() - a.getLng());
        double h = Math.pow(Math.sin(dLat / 2), 2) + Math.cos(Math.toRadians(a.getLat())) * Math.cos(Math.toRadians(b.getLat())) * Math.pow(Math.sin(dLng / 2),
            2);
        return 6371 * 2 * Math.asin(Math.sqrt(h));
    }

    /**
     * Register the generated service implementation and keep the server alive until shutdown.
     */
    public static void main(String[] args) throws IOException, InterruptedException {
        Server server = ServerBuilder.forPort(PORT).addService(new DeliveryServiceImpl()).build().start();
        System.out.println("gRPC DeliveryService on localhost:" + PORT);
        Runtime.getRuntime().addShutdownHook(new Thread(server::shutdown));
        server.awaitTermination();
    }
}
