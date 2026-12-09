package com.example.payments.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A programmable stand-in for core banking: a JDK HTTP server on a free local port that answers
 * GET /core/accounts/{number}/status like the core-banking-fake module does. A test sets its mood: a
 * status per account (OPEN by default; UNKNOWN answers 404), a delay, failures (503). One shared instance
 * serves the integration tests; unit tests start their own.
 */
public final class StubCoreBanking implements AutoCloseable {

    private static final StubCoreBanking SHARED = start();
    private static final String PREFIX = "/core/accounts/";

    private final HttpServer server;
    private final Map<String, String> statuses = new ConcurrentHashMap<>();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger failuresLeft = new AtomicInteger();
    private final List<String> correlationIds = new CopyOnWriteArrayList<>();
    private volatile boolean failAll;
    private volatile long delayMillis;

    private StubCoreBanking(HttpServer server) {
        this.server = server;
    }

    public static StubCoreBanking start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            StubCoreBanking stub = new StubCoreBanking(server);
            server.createContext(PREFIX, stub::handle);
            // One thread per request, like a real server: concurrent calls must not queue behind each other.
            server.setExecutor(Executors.newCachedThreadPool(task -> {
                Thread thread = new Thread(task, "stub-core-banking");
                thread.setDaemon(true);
                return thread;
            }));
            server.start();
            return stub;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static StubCoreBanking shared() {
        return SHARED;
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** OPEN, BLOCKED or CLOSED is answered as such; UNKNOWN answers 404. Anything else is sent as it is. */
    public StubCoreBanking status(String accountNumber, String status) {
        statuses.put(accountNumber, status);
        return this;
    }

    public StubCoreBanking failNext(int times) {
        failuresLeft.set(times);
        return this;
    }

    public StubCoreBanking failAll(boolean on) {
        failAll = on;
        return this;
    }

    public StubCoreBanking delay(Duration delay) {
        delayMillis = delay.toMillis();
        return this;
    }

    public int calls() {
        return calls.get();
    }

    public List<String> correlationIds() {
        return correlationIds;
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        calls.incrementAndGet();
        String correlationId = exchange.getRequestHeaders().getFirst("X-Correlation-Id");
        if (correlationId != null) {
            correlationIds.add(correlationId);
        }
        if (delayMillis > 0) {
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        String path = exchange.getRequestURI().getPath();
        String account = path.substring(PREFIX.length(), path.length() - "/status".length());
        try {
            if (failAll || failuresLeft.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                reply(exchange, 503, "{\"title\":\"Service Unavailable\"}");
                return;
            }
            String status = statuses.getOrDefault(account, "OPEN");
            if (status.equals("UNKNOWN")) {
                reply(exchange, 404, "{\"title\":\"Not Found\"}");
            } else {
                reply(exchange, 200, "{\"accountNumber\":\"" + account + "\",\"status\":\"" + status + "\"}");
            }
        } catch (IOException clientGone) {
            // The caller timed out and closed the connection while we were "slow": nothing to answer to.
        }
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
