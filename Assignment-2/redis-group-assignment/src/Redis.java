import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/** Minimal RESP2 client for the lab; ordinary commands use a bounded connection pool. */
public final class Redis implements AutoCloseable {
    public static final class RedisError extends RuntimeException {

        public RedisError(String msg) {
            super(msg);
        }
    }
    private static final int MAX_CONNECTIONS = 64;
    private static final LinkedBlockingQueue<Redis> POOL = new LinkedBlockingQueue<>();
    private static final AtomicInteger CREATED = new AtomicInteger();

    /**
     * Borrow a pooled connection, execute one command, return healthy connections and discard
     * failed sockets.
     */
    public static Object call(Object... args) {
        Redis conn = borrow();
        boolean healthy = true;
        try {
            return conn.send(args);
        } catch (IOException e) {
            healthy = false;
            throw new UncheckedIOException("Redis connection failed", e);
        } finally {
            if (healthy) POOL.offer(conn);
            else {
                conn.close();
                CREATED.decrementAndGet();
            }
        }
    }

    public static String str(Object... args) {
        Object r = call(args);
        return r == null ? null : r.toString();
    }

    public static long num(Object... args) {
        Object r = call(args);
        return r == null ? 0 : r instanceof Long l ? l : Long.parseLong(r.toString());
    }

    @SuppressWarnings("unchecked")
    public static List<Object> list(Object... args) {
        return (List<Object>) call(args);
    }

    /**
     * Build EVAL with explicit key count so Redis can distinguish KEYS from ARGV.
     */
    public static Object eval(String luaScript, List<String> keys, Object... args) {
        List<Object> cmd = new ArrayList<>(List.of("EVAL", luaScript, keys.size()));
        cmd.addAll(keys);
        Collections.addAll(cmd, args);
        return call(cmd.toArray());
    }

    /**
     * Bound the number of TCP connections and wait when the pool is saturated.
     */
    private static Redis borrow() {
        while (true) {
            Redis c = POOL.poll();
            if (c != null) return c;
            if (CREATED.incrementAndGet() <= MAX_CONNECTIONS) {
                try {
                    return open();
                } catch (IOException | RuntimeException e) {
                    CREATED.decrementAndGet();
                    throw new IllegalStateException("Cannot connect to Redis at " + host() + ":" + port(), e);
                }
            }
            CREATED.decrementAndGet();
            try {
                c = POOL.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (c != null) return c;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    /**
     * Open a dedicated connection because a RESP2 subscription cannot share a normal request-
     * response socket.
     */
    public static Subscription subscribe(String... channels) {
        try {
            Redis conn = open();
            Object[] cmd = new Object[channels.length + 1];
            cmd[0] = "SUBSCRIBE";
            System.arraycopy(channels, 0, cmd, 1, channels.length);
            conn.write(cmd);
            for (int i = 0; i < channels.length; i++) conn.read();
            return new Subscription(conn);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
    public static final class Subscription implements AutoCloseable {
        private final Redis conn;
        Subscription(Redis conn) {
            this.conn = conn;
        }

        /**
         * Wait for a Pub/Sub message with a timeout so callers can send keep-alives.
         */
        public String next(long timeoutMs) {
            try {
                while (true) {
                    Object first = conn.readWithTimeout(timeoutMs);
                    if (first == null) return null;
                    List<?> msg = (List<?>) first;
                    if ("message".equals(msg.get(0))) return (String) msg.get(2);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        public void close() {
            conn.close();
        }
    }
    private final Socket socket;
    private final BufferedInputStream in;
    private final BufferedOutputStream out;

    private Redis(Socket socket) throws IOException {
        this.socket = socket;
        in = new BufferedInputStream(socket.getInputStream());
        out = new BufferedOutputStream(socket.getOutputStream());
    }

    static Redis open() throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host(), port()), 3000);
        s.setTcpNoDelay(true);
        Redis r = new Redis(s);
        String password = System.getenv("REDIS_PASSWORD");
        if (password != null && !password.isBlank()) r.send("AUTH", password);
        return r;
    }

    static String host() {
        return Optional.ofNullable(System.getenv("REDIS_HOST")).orElse("localhost");
    }

    static int port() {
        return Integer.parseInt(Optional.ofNullable(System.getenv("REDIS_PORT")).orElse("6379"));
    }

    /**
     * Serialize a request-response pair on the socket.
     */
    synchronized Object send(Object... args) throws IOException {
        write(args);
        Object reply = read();
        if (reply instanceof RedisError e) throw e;
        return reply;
    }

    /**
     * Encode the command as a RESP array of UTF-8 bulk strings.
     */
    void write(Object... args) throws IOException {
        out.write(('*' + String.valueOf(args.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        for (Object a : args) {
            byte[] b = String.valueOf(a).getBytes(StandardCharsets.UTF_8);
            out.write(('$' + String.valueOf(b.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(b);
            out.write('\r');
            out.write('\n');
        }
        out.flush();
    }

    /**
     * Parse a Redis reply according to its RESP type prefix.
     */
    Object read() throws IOException {
        int type = in.read();
        if (type == - 1) throw new EOFException("Redis closed connection");
        return read(type);
    }
    Object readWithTimeout(long timeoutMs) throws IOException {
        socket.setSoTimeout((int) Math.max(1, timeoutMs));
        int type;
        try {
            type = in.read();
        } catch (SocketTimeoutException e) {
            return null;
        } finally {
            socket.setSoTimeout(0);
        }
        if (type == - 1) throw new EOFException("Redis closed connection");
        return read(type);
    }

    /**
     * Parse a Redis reply according to its RESP type prefix.
     */
    private Object read(int type) throws IOException {
        String line = line();
        return switch (type) {
            case '+' -> line;
            case '-' -> new RedisError(line);
            case ':' -> Long.parseLong(line);
            case '$' -> {
                int len = Integer.parseInt(line);
                if (len < 0) yield null;
                byte[] data = in.readNBytes(len);
                if (data.length != len || in.readNBytes(2).length != 2) throw new EOFException();
                yield new String(data, StandardCharsets.UTF_8);
            }
            case '*' -> {
                int n = Integer.parseInt(line);
                if (n < 0) yield null;
                List<Object> items = new ArrayList<>(n);
                for (int i = 0; i < n; i++) items.add(read());
                yield items;
            }
            default -> throw new IOException("Unexpected reply type " + (char) type);
        };
    }

    private String line() throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) != '\r') {
            if (c == - 1) throw new EOFException();
            b.append((char) c);
        }
        if (in.read() != '\n') throw new IOException("Bad RESP line");
        return b.toString();
    }

    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
