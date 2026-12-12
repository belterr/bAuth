package dev.belterr.bauth.core.network;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * A minimal Redis client for one pub/sub channel: {@code PUBLISH} on one connection and
 * {@code SUBSCRIBE} on another, with optional {@code AUTH} and TLS. Speaks RESP2, which every Redis
 * since 2.0 and its forks (Valkey, KeyDB, Dragonfly) understand.
 *
 * <p>Redis pub/sub keeps nothing: a message published while this side is disconnected is lost. The
 * subscription reconnects on its own, waiting 1, 2, 4... up to 30 seconds between tries, and pings
 * the server when the channel has been quiet for {@link #PING_EVERY}, so a connection that died
 * without closing is noticed. Each connection has its own thread; none of this blocks the caller.
 */
public final class RedisLink implements AutoCloseable {

    /** How to reach Redis. {@code username} may be empty (Redis before 6, or the default user). */
    public record Settings(String host, int port, String username, String password, boolean ssl, String channel) {
        public Settings {
            Objects.requireNonNull(host, "host");
            Objects.requireNonNull(channel, "channel");
            username = username == null ? "" : username;
            password = password == null ? "" : password;
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("Redis port must be between 1 and 65535");
            }
            if (channel.isBlank()) {
                throw new IllegalArgumentException("Redis channel cannot be empty");
            }
        }

        @Override
        public String toString() {
            // Never the password.
            return (ssl ? "rediss://" : "redis://") + host + ":" + port + " channel " + channel;
        }
    }

    /** What happens to the subscription, for the log. */
    public interface Events {
        /** Subscribed, the first time or again after a failure. */
        void subscribed();

        /** The subscription failed or was lost; it is tried again after {@code retryIn}. */
        void lost(Exception cause, Duration retryIn);
    }

    /** An error reply from Redis, such as a wrong password. */
    public static final class RedisError extends IOException {
        private static final long serialVersionUID = 1L;

        RedisError(String message) {
            super(message);
        }
    }

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    static final Duration PING_EVERY = Duration.ofSeconds(15);
    static final Duration MAX_RETRY = Duration.ofSeconds(30);

    private final Settings settings;
    private final Consumer<String> onMessage;
    private final Events events;
    private final Duration firstRetry;
    private final ExecutorService publisher = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "bAuth-Redis-Publish");
        thread.setDaemon(true);
        return thread;
    });
    private final Thread subscriber;
    private volatile boolean closed;
    private volatile Socket subscription;
    /** Only touched on the publisher thread. */
    private Socket publishing;

    /**
     * @param onMessage receives each message of the channel, on the subscription's thread
     */
    public RedisLink(Settings settings, Consumer<String> onMessage, Events events) {
        this(settings, onMessage, events, Duration.ofSeconds(1));
    }

    RedisLink(Settings settings, Consumer<String> onMessage, Events events, Duration firstRetry) {
        this.settings = settings;
        this.onMessage = onMessage;
        this.events = events;
        this.firstRetry = firstRetry;
        this.subscriber = new Thread(this::subscribeLoop, "bAuth-Redis-Subscribe");
        this.subscriber.setDaemon(true);
    }

    /** Starts the subscription in the background. */
    public void start() {
        subscriber.start();
    }

    /** Publishes on the channel. Completes with how many subscribers got it, or fails. */
    public CompletableFuture<Long> publish(String message) {
        CompletableFuture<Long> result = new CompletableFuture<>();
        try {
            publisher.execute(() -> {
                try {
                    result.complete(publishNow(message));
                } catch (IOException | RuntimeException e) {
                    result.completeExceptionally(e);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            result.completeExceptionally(new IOException("The Redis link is closed"));
        }
        return result;
    }

    /** Tries once more on a new connection if the kept one turned out to be dead. */
    private long publishNow(String message) throws IOException {
        for (int attempt = 0; ; attempt++) {
            boolean reused = publishing != null;
            try {
                if (publishing == null) {
                    publishing = connect();
                    publishing.setSoTimeout((int) CONNECT_TIMEOUT.toMillis());
                }
                write(publishing.getOutputStream(), "PUBLISH", settings.channel(), message);
                Object reply = read(publishing.getInputStream());
                if (reply instanceof Long receivers) {
                    return receivers;
                }
                throw new IOException("Unexpected reply to PUBLISH: " + reply);
            } catch (IOException e) {
                closeQuietly(publishing);
                publishing = null;
                if (!reused || attempt > 0 || e instanceof RedisError || closed) {
                    throw e;
                }
            }
        }
    }

    private void subscribeLoop() {
        Duration wait = firstRetry;
        while (!closed) {
            Socket socket = null;
            try {
                socket = connect();
                subscription = socket;
                if (closed) {
                    return;
                }
                socket.setSoTimeout((int) PING_EVERY.toMillis());
                InputStream in = new BufferedInputStream(socket.getInputStream());
                OutputStream out = socket.getOutputStream();
                write(out, "SUBSCRIBE", settings.channel());
                expectSubscribed(read(in));
                events.subscribed();
                wait = firstRetry;
                boolean pinged = false;
                while (!closed) {
                    Object reply;
                    try {
                        reply = read(in);
                    } catch (SocketTimeoutException e) {
                        if (pinged) {
                            throw new IOException("Redis did not answer a ping");
                        }
                        write(out, "PING");
                        pinged = true;
                        continue;
                    }
                    pinged = false;
                    if (reply instanceof List<?> parts && parts.size() == 3 && "message".equals(parts.get(0))
                            && parts.get(2) instanceof String message) {
                        try {
                            onMessage.accept(message);
                        } catch (RuntimeException e) {
                            // A bad message must not end the subscription.
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                if (closed) {
                    return;
                }
                events.lost(e, wait);
                try {
                    Thread.sleep(wait.toMillis());
                } catch (InterruptedException interrupted) {
                    return;
                }
                wait = wait.multipliedBy(2).compareTo(MAX_RETRY) > 0 ? MAX_RETRY : wait.multipliedBy(2);
            } finally {
                closeQuietly(socket);
            }
        }
    }

    private void expectSubscribed(Object reply) throws IOException {
        if (!(reply instanceof List<?> parts) || parts.isEmpty() || !"subscribe".equals(parts.get(0))) {
            throw new IOException("Unexpected reply to SUBSCRIBE: " + reply);
        }
    }

    private Socket connect() throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(settings.host(), settings.port()), (int) CONNECT_TIMEOUT.toMillis());
            socket.setSoTimeout((int) CONNECT_TIMEOUT.toMillis());
            socket.setKeepAlive(true);
            if (settings.ssl()) {
                SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                        .createSocket(socket, settings.host(), settings.port(), true);
                SSLParameters parameters = tls.getSSLParameters();
                // Checks that the certificate is for this host, not only that it is trusted.
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(parameters);
                tls.startHandshake();
                socket = tls;
            }
            if (!settings.password().isEmpty()) {
                if (settings.username().isEmpty()) {
                    write(socket.getOutputStream(), "AUTH", settings.password());
                } else {
                    write(socket.getOutputStream(), "AUTH", settings.username(), settings.password());
                }
                Object reply = read(socket.getInputStream());
                if (!"OK".equals(reply)) {
                    throw new IOException("Unexpected reply to AUTH: " + reply);
                }
            }
            return socket;
        } catch (IOException | RuntimeException e) {
            closeQuietly(socket);
            throw e;
        }
    }

    /** Ends both connections and their threads. Messages not yet published are dropped. */
    @Override
    public void close() {
        closed = true;
        closeQuietly(subscription);
        subscriber.interrupt();
        publisher.shutdownNow();
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Nothing else to do.
            }
        }
    }

    // --- RESP2 -----------------------------------------------------------------------------------

    static void write(OutputStream out, String... parts) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        buffer.writeBytes(("*" + parts.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
        for (String part : parts) {
            byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
            buffer.writeBytes(("$" + bytes.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            buffer.writeBytes(bytes);
            buffer.writeBytes(new byte[] {'\r', '\n'});
        }
        out.write(buffer.toByteArray());
        out.flush();
    }

    /** One reply: a String (simple or bulk; null for a null bulk), a Long, or a List. Errors are thrown. */
    static Object read(InputStream in) throws IOException {
        int type = in.read();
        if (type < 0) {
            throw new EOFException("Redis closed the connection");
        }
        String line = line(in);
        switch (type) {
            case '+':
                return line;
            case '-':
                throw new RedisError(line);
            case ':':
                return Long.parseLong(line);
            case '$': {
                int length = Integer.parseInt(line);
                if (length < 0) {
                    return null;
                }
                if (length > 16 * 1024 * 1024) {
                    throw new IOException("Redis reply too long");
                }
                byte[] bytes = in.readNBytes(length);
                if (bytes.length < length || in.read() != '\r' || in.read() != '\n') {
                    throw new EOFException("Redis closed the connection");
                }
                return new String(bytes, StandardCharsets.UTF_8);
            }
            case '*': {
                int count = Integer.parseInt(line);
                if (count < 0) {
                    return null;
                }
                if (count > 1024) {
                    throw new IOException("Redis reply too long");
                }
                List<Object> items = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    items.add(read(in));
                }
                return items;
            }
            default:
                throw new IOException("Not a Redis reply");
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        while (true) {
            int c = in.read();
            if (c < 0) {
                throw new EOFException("Redis closed the connection");
            }
            if (c == '\r') {
                if (in.read() != '\n') {
                    throw new IOException("Not a Redis reply");
                }
                return line.toString();
            }
            if (line.length() > 64 * 1024) {
                throw new IOException("Redis reply too long");
            }
            line.append((char) c);
        }
    }
}
