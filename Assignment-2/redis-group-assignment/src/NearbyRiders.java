import java.util.*;

final class NearbyRiders {
    static final String GEO_KEY = "riders:geo";
    static final int ALIVE_TTL_SECONDS = 30;
    record Nearby(String riderId, double distanceKm) {
    }

    static String aliveKey(String riderId) {
        return "rider:" + riderId + ":alive";
    }

    /**
     * Write longitude before latitude and refresh a separate heartbeat key; GEO members cannot
     * expire individually.
     */
    static void updateLocation(String riderId, double lat, double lng) {
        Redis.call("GEOADD", GEO_KEY, lng, lat, riderId);
        Redis.call("SET", aliveKey(riderId), 1, "EX", ALIVE_TTL_SECONDS);
    }

    /**
     * Search by radius in nearest-first order, skip expired riders and lazily remove stale
     * members.
     */
    @SuppressWarnings("unchecked")
    static List<Nearby> nearby(double lat, double lng, double radiusKm, int limit) {
        if (limit <= 0) return List.of();
        List<Nearby> out = new ArrayList<>();
        for (Object row : Redis.list("GEOSEARCH", GEO_KEY, "FROMLONLAT", lng, lat, "BYRADIUS", radiusKm, "km", "ASC",
            "WITHDIST")) {
            List<?> fields = (List<?>) row;
            String id = fields.get(0).toString();
            if (Redis.num("EXISTS", aliveKey(id)) == 0) {
                Redis.call("ZREM", GEO_KEY, id);
                continue;
            }
            if (out.size() < limit) out.add(new Nearby(id, Double.parseDouble(fields.get(1).toString())));
        }
        return out;
    }

    /**
     * Remove the GEO member and its heartbeat when a rider logs out.
     */
    static void goOffline(String riderId) {
        Redis.call("ZREM", GEO_KEY, riderId);
        Redis.call("DEL", aliveKey(riderId));
    }

    private NearbyRiders() {
    }
}
