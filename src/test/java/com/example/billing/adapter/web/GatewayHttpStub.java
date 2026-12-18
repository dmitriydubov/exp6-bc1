package com.example.billing.adapter.web;

import com.example.billing.application.PaymentGatewayPort;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Thread-safe local HTTP stub for external payment gateway integration tests.
 */
final class GatewayHttpStub implements AutoCloseable {

    record RecordedRequest(
            String method,
            String path,
            String query,
            String contentType,
            String idempotencyKey,
            String body
    ) {
    }

    record StubReply(
            int status,
            String jsonBody,
            long delayMillis,
            CountDownLatch entered,
            CountDownLatch proceed
    ) {
        static StubReply of(int status, String jsonBody) {
            return new StubReply(status, jsonBody, 0L, null, null);
        }

        static StubReply delayed(int status, String jsonBody, long delayMillis) {
            return new StubReply(status, jsonBody, delayMillis, null, null);
        }

        static StubReply held(int status, String jsonBody, CountDownLatch entered, CountDownLatch proceed) {
            return new StubReply(status, jsonBody, 0L, entered, proceed);
        }
    }

    static final class MutableClock extends Clock {
        private volatile Instant current = Instant.parse("2027-03-10T12:00:00Z");

        void set(Instant instant) {
            this.current = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    static final class TxBoundaryVerifier implements BeanPostProcessor {
        final AtomicInteger violations = new AtomicInteger();
        final AtomicInteger verifiedCalls = new AtomicInteger();

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
            if (!(bean instanceof PaymentGatewayPort delegate)) {
                return bean;
            }
            return new PaymentGatewayPort() {
                @Override
                public ChargeGatewayOutcome charge(ChargeGatewayRequest request) {
                    checkNoTx();
                    return delegate.charge(request);
                }

                @Override
                public RefundGatewayOutcome refund(RefundGatewayRequest request) {
                    checkNoTx();
                    return delegate.refund(request);
                }

                @Override
                public ChargeStatusOutcome getChargeStatus(String merchantReference) {
                    checkNoTx();
                    return delegate.getChargeStatus(merchantReference);
                }

                @Override
                public RefundStatusOutcome getRefundStatus(String merchantReference) {
                    checkNoTx();
                    return delegate.getRefundStatus(merchantReference);
                }

                private void checkNoTx() {
                    verifiedCalls.incrementAndGet();
                    if (TransactionSynchronizationManager.isActualTransactionActive()) {
                        violations.incrementAndGet();
                    }
                }
            };
        }
    }

    private final HttpServer server;
    private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    private final Map<String, Queue<StubReply>> queues = new ConcurrentHashMap<>();
    private final Map<String, StubReply> defaults = new ConcurrentHashMap<>();

    GatewayHttpStub() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/v1/charges", this::handle);
            server.createContext("/v1/refunds", this::handle);
            reset();
            server.start();
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void reset() {
        requests.clear();
        queues.clear();
        defaults.clear();
        defaults.put("POST /v1/charges", StubReply.of(
                201, "{\"chargeId\":\"ch_1\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));
        defaults.put("POST /v1/refunds", StubReply.of(
                201, "{\"refundId\":\"re_1\",\"status\":\"SUCCEEDED\"}"));
        defaults.put("GET /v1/charges", StubReply.of(
                200, "{\"chargeId\":\"ch_1\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));
        defaults.put("GET /v1/refunds", StubReply.of(
                200, "{\"refundId\":\"re_1\",\"status\":\"SUCCEEDED\"}"));
    }

    void enqueue(String methodAndPath, StubReply... replies) {
        Queue<StubReply> q = queues.computeIfAbsent(methodAndPath, k -> new ConcurrentLinkedQueue<>());
        q.addAll(List.of(replies));
    }

    void setDefault(String methodAndPath, StubReply reply) {
        defaults.put(methodAndPath, reply);
    }

    List<RecordedRequest> requests() {
        return List.copyOf(requests);
    }

    List<RecordedRequest> requestsFor(String method, String path) {
        return requests.stream()
                .filter(r -> r.method().equals(method) && r.path().equals(path))
                .toList();
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getQuery();
        String ct = exchange.getRequestHeaders().getFirst("Content-Type");
        String idem = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(new RecordedRequest(method, path, query, ct, idem, body));

        String key = method + " " + path;
        Queue<StubReply> q = queues.get(key);
        StubReply reply = q != null ? q.poll() : null;
        if (reply == null) {
            reply = defaults.getOrDefault(key, StubReply.of(500, "{}"));
        }
        if (reply.entered() != null) {
            reply.entered().countDown();
        }
        if (reply.proceed() != null) {
            try {
                reply.proceed().await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        if (reply.delayMillis() > 0) {
            try {
                Thread.sleep(reply.delayMillis());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] bytes = reply.jsonBody().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(reply.status(), bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
