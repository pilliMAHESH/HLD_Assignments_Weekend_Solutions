import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletionStage;

public class ChatClient {

    /**
     * Use the JDK WebSocket client, read console lines and send JSON messages; /quit performs a
     * normal close.
     */
    public static void main(String[] args) throws Exception {
        String order = args.length > 0 ? args[0] : "ord_42";
        String user = args.length > 1 ? args[1] : "terminal-" + (int)(Math.random() * 100);
        URI uri = URI.create("ws://localhost:8084/chat?order=" + enc(order) + "&user=" + enc(user));
        WebSocket ws = HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(uri, new PrintingListener()).join();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in))) {
            for (String line; (line = reader.readLine()) != null; ) {
                if (line.equals("/quit")) break;
                String escaped = line.replace("\\", "\\\\").replace("\"", "\\\"").replace("\t", "\\t");
                ws.sendText("{\"type\":\"message\",\"text\":\"" + escaped + "\"}", true).join();
            }
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").join();
        }
    }
    static final class PrintingListener implements WebSocket.Listener {
        private final StringBuilder partial = new StringBuilder();

        /**
         * Request one incoming message to activate listener demand.
         */
        public void onOpen(WebSocket ws) {
            System.out.println("[open] handshake done");
            ws.request(1);
        }

        /**
         * Assemble fragments and request the next message after processing the current one.
         */
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                System.out.println("<< " + partial);
                partial.setLength(0);
            }
            ws.request(1);
            return null;
        }

        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            System.out.println("[closed] " + code + " " + reason);
            return null;
        }

        public void onError(WebSocket ws, Throwable error) {
            System.out.println("[error] " + error);
        }
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
