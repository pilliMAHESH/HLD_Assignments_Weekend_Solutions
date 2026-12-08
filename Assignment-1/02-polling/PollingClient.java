import java.net.URI;
import java.net.http.*;
import java.time.*;
import java.util.*;
import java.util.regex.*;

public class PollingClient {
    static final String BASE = "http://localhost:8082";
    static final HttpClient HTTP = HttpClient.newHttpClient();
    static int requests = 0, wasted = 0, missed = 0;
    static final List<Long> lags = new ArrayList<>();

    /**
     * Place an order, choose a polling strategy, then print measured request count, delay and
     * missed steps.
     */
    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "short";
        long intervalMs = args.length > 1 ? Long.parseLong(args[1]) : 2000;
        String id = field(send("POST", "/orders", "{}").body(), "orderId");
        System.out.println("Placed order " + id + " -- tracking with " + mode);
        long start = System.currentTimeMillis();
        if (mode.equals("long")) longPoll(id);
        else shortPoll(id, intervalMs);
        long avgLag = lags.stream().mapToLong(Long::longValue).sum() / Math.max(1, lags.size());
        System.out.printf("%nSCORECARD (%s)%nTotal time: %.1f s%nHTTP requests: %d%nWasted requests: %d%nAvg notice delay: %d ms%nMissed status steps: %d%n",
            mode, (System.currentTimeMillis() - start) / 1000.0, requests, wasted, avgLag, missed);
    }

    /**
     * Poll on a fixed interval; identical versions count as wasted HTTP calls.
     */
    static void shortPoll(String id, long intervalMs) throws Exception {
        int previous = 0;
        while (true) {
            var res = send("GET", "/orders/" + id + "/status", null);
            requests++;
            if (res.statusCode() != 200) throw new IllegalStateException("HTTP " + res.statusCode());
            String body = res.body();
            int version = Integer.parseInt(field(body, "version"));
            if (version == previous) wasted++;
            else {
                onUpdate(body, previous);
                previous = version;
            }
            if ("DELIVERED".equals(field(body, "status"))) return;
            Thread.sleep(intervalMs);
        }
    }

    /**
     * Immediately reissue after a response or 204 timeout; send the most recently observed
     * version.
     */
    static void longPoll(String id) throws Exception {
        int previous = 0;
        while (true) {
            var res = send("GET", "/orders/" + id + "/status?sinceVersion=" + previous + "&timeoutMs=10000", null);
            requests++;
            if (res.statusCode() == 204) {
                wasted++;
                continue;
            }
            if (res.statusCode() != 200) throw new IllegalStateException("HTTP " + res.statusCode());
            String body = res.body();
            onUpdate(body, previous);
            previous = Integer.parseInt(field(body, "version"));
            if ("DELIVERED".equals(field(body, "status"))) return;
        }
    }

    /**
     * Compare successive versions to detect skipped steps and measure observation lag.
     */
    static void onUpdate(String body, int previousVersion) {
        int version = Integer.parseInt(field(body, "version"));
        long lag = System.currentTimeMillis() - Long.parseLong(field(body, "changedAt"));
        if (previousVersion > 0 && version > previousVersion + 1) {
            missed += version - previousVersion - 1;
            System.out.printf("!! skipped %d status changes%n", version - previousVersion - 1);
        }
        lags.add(lag);
        System.out.printf("%s %s v%d (noticed %d ms late)%n", LocalTime.now(), field(body, "status"), version, lag);
    }

    /**
     * Reuse an HTTP client and set a deadline longer than the server wait.
     */
    static HttpResponse<String> send(String method, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(BASE + path)).timeout(Duration.ofSeconds(40)).method(method,
            body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
        var r = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() >= 400) throw new IllegalStateException("HTTP " + r.statusCode() + ": " + r.body());
        return r;
    }

    static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*(\"([^\"]*)\"|[-\\d.]+)").matcher(json);
        if (!m.find()) return null;
        return m.group(2) != null ? m.group(2) : m.group(1);
    }
}
