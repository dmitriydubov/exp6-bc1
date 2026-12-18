package com.example.billing.adapter.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.application.PaymentGatewayPort.ChargeGatewayOutcome;
import com.example.billing.application.PaymentGatewayPort.ChargeGatewayRequest;
import com.example.billing.application.PaymentGatewayPort.ChargeStatusOutcome;
import com.example.billing.application.PaymentGatewayPort.RefundGatewayOutcome;
import com.example.billing.application.PaymentGatewayPort.RefundGatewayRequest;
import com.example.billing.application.PaymentGatewayPort.RefundStatusOutcome;
import com.example.billing.domain.Money;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RestClientPaymentGatewayTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger nextStatus = new AtomicInteger(201);
    private final AtomicReference<String> nextBody = new AtomicReference<>(
            "{\"chargeId\":\"ch_1\",\"status\":\"SUCCEEDED\",\"declineCode\":null}");
    private final AtomicLong delayMillis = new AtomicLong(0);
    private final AtomicReference<String> lastRequestBody = new AtomicReference<>();
    private final AtomicReference<String> lastIdempotencyKey = new AtomicReference<>();
    private final AtomicReference<String> lastContentType = new AtomicReference<>();
    private final AtomicReference<String> lastQuery = new AtomicReference<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/v1/", exchange -> {
            lastContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            lastIdempotencyKey.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            lastQuery.set(exchange.getRequestURI().getQuery());
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            lastRequestBody.set(new String(reqBytes, StandardCharsets.UTF_8));
            long sleep = delayMillis.get();
            if (sleep > 0) {
                try {
                    Thread.sleep(sleep);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] resp = nextBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(nextStatus.get(), resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("AC-2: Charge request sends configured currency, Idempotency-Key, and JSON payload")
    void ac2SendsConfiguredCurrencyAndHeaders() {
        RestClientPaymentGateway gw = new RestClientPaymentGateway(
                baseUrl, Duration.ofSeconds(1), Duration.ofSeconds(2));
        ChargeGatewayOutcome out = gw.charge(new ChargeGatewayRequest(
                "pay-eur-1", Money.parse("120.50"), "EUR", "Invoice inv-1"));
        assertEquals(ChargeGatewayOutcome.Kind.SUCCEEDED, out.kind());
        assertEquals("ch_1", out.chargeId());
        assertEquals("pay-eur-1", lastIdempotencyKey.get());
        assertTrue(lastContentType.get().startsWith("application/json"));
        assertTrue(lastRequestBody.get().contains("\"currency\":\"EUR\""));
        assertTrue(lastRequestBody.get().contains("\"merchantReference\":\"pay-eur-1\""));
        assertTrue(lastRequestBody.get().contains("\"amount\":\"120.50\""));
        assertTrue(lastRequestBody.get().contains("\"description\":\"Invoice inv-1\""));
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-infra-errors")
    @DisplayName("AC-38: Classifies charge and refund 201, 4xx rejections, timeouts, closed ports, and malformed bodies")
    void ac38ClassifiesGatewayResponsesAndFaults() throws IOException {
        RestClientPaymentGateway gw = new RestClientPaymentGateway(
                baseUrl, Duration.ofMillis(250), Duration.ofMillis(250));
        ChargeGatewayRequest cReq = new ChargeGatewayRequest("p-1", Money.parse("10.00"), "USD", "Invoice S");
        RefundGatewayRequest rReq = new RefundGatewayRequest("ch_1", "r-1", Money.parse("5.00"));

        nextStatus.set(201);
        nextBody.set("{\"chargeId\":\"ch_p\",\"status\":\"PENDING\",\"declineCode\":null}");
        assertEquals(ChargeGatewayOutcome.Kind.PENDING, gw.charge(cReq).kind());

        nextBody.set("{\"chargeId\":\"ch_d\",\"status\":\"DECLINED\",\"declineCode\":\"do_not_honor\"}");
        ChargeGatewayOutcome dec = gw.charge(cReq);
        assertEquals(ChargeGatewayOutcome.Kind.FAILED, dec.kind());
        assertEquals("DECLINED:do_not_honor", dec.failureReason());

        nextBody.set("{\"chargeId\":\"ch_d2\",\"status\":\"DECLINED\",\"declineCode\":null}");
        assertEquals("DECLINED:", gw.charge(cReq).failureReason());

        for (int rejCode : new int[]{400, 409, 422}) {
            nextStatus.set(rejCode);
            nextBody.set("{}");
            ChargeGatewayOutcome rej = gw.charge(cReq);
            assertEquals(ChargeGatewayOutcome.Kind.FAILED, rej.kind());
            assertEquals("GATEWAY_REJECTED:" + rejCode, rej.failureReason());
            assertNull(rej.chargeId());

            RefundGatewayOutcome rRej = gw.refund(rReq);
            assertEquals(RefundGatewayOutcome.Kind.FAILED, rRej.kind());
            assertEquals("GATEWAY_REJECTED:" + rejCode, rRej.failureReason());
        }

        nextStatus.set(201);
        for (String badJson : new String[]{
                "{broken", "[]", "",
                "{\"chargeId\":\"ch_1\",\"status\":\"UNKNOWN\"}",
                "{\"chargeId\":\"\",\"status\":\"SUCCEEDED\"}",
                "{\"chargeId\":\"" + "c".repeat(201) + "\",\"status\":\"SUCCEEDED\"}",
                "{\"chargeId\":\"ch_1\",\"status\":\"DECLINED\",\"declineCode\":\"" + "d".repeat(201) + "\"}",
                "{\"chargeId\":\"ch_1\",\"status\":\"DECLINED\",\"declineCode\":123}"
        }) {
            nextBody.set(badJson);
            assertTrue(gw.charge(cReq).isTransient(), "Expected transient for: " + badJson);
        }

        nextBody.set("{\"refundId\":\"re_ok\",\"status\":\"SUCCEEDED\"}");
        assertEquals("re_ok", gw.refund(rReq).gatewayRefundId());
        nextBody.set("{\"refundId\":\"re_f\",\"status\":\"FAILED\"}");
        RefundGatewayOutcome rf = gw.refund(rReq);
        assertEquals(RefundGatewayOutcome.Kind.FAILED, rf.kind());
        assertEquals("FAILED", rf.failureReason());
        nextBody.set("{\"refundId\":\"re_p\",\"status\":\"PENDING\"}");
        assertTrue(gw.refund(rReq).isTransient());
        nextBody.set("{\"refundId\":\"" + "r".repeat(201) + "\",\"status\":\"SUCCEEDED\"}");
        assertTrue(gw.refund(rReq).isTransient());

        delayMillis.set(600);
        nextBody.set("{\"chargeId\":\"ch_slow\",\"status\":\"SUCCEEDED\"}");
        assertTrue(gw.charge(cReq).isTransient());
        delayMillis.set(0);

        int closedPort;
        try (ServerSocket ss = new ServerSocket(0)) {
            closedPort = ss.getLocalPort();
        }
        RestClientPaymentGateway deadGw = new RestClientPaymentGateway(
                "http://127.0.0.1:" + closedPort, Duration.ofMillis(200), Duration.ofMillis(200));
        assertTrue(deadGw.charge(cReq).isTransient());
        assertTrue(deadGw.refund(rReq).isTransient());
        assertEquals(ChargeStatusOutcome.Kind.TRANSIENT_ERROR, deadGw.getChargeStatus("p-1").kind());
        assertEquals(RefundStatusOutcome.Kind.TRANSIENT_ERROR, deadGw.getRefundStatus("r-1").kind());
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 202, 301, 401, 403, 404, 429, 500, 502, 503, 504})
    @Tag("risk-infra-errors")
    @DisplayName("AC-38: Unexpected and 5xx/429 HTTP codes on POST are treated as transient errors")
    void ac38PostUnexpectedStatusCodesAreTransient(int statusCode) {
        RestClientPaymentGateway gw = new RestClientPaymentGateway(
                baseUrl, Duration.ofSeconds(1), Duration.ofSeconds(1));
        nextStatus.set(statusCode);
        nextBody.set("{\"chargeId\":\"ch_1\",\"status\":\"SUCCEEDED\"}");
        assertTrue(gw.charge(new ChargeGatewayRequest("p-1", Money.parse("10.00"), "USD", "Invoice S")).isTransient());
        assertTrue(gw.refund(new RefundGatewayRequest("ch_1", "r-1", Money.parse("5.00"))).isTransient());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-38: Status GET classifies 200, 404, and non-200/404 responses")
    void ac38GetStatusClassification() {
        RestClientPaymentGateway gw = new RestClientPaymentGateway(
                baseUrl, Duration.ofSeconds(1), Duration.ofSeconds(1));

        nextStatus.set(200);
        nextBody.set("{\"chargeId\":\"ch_get\",\"status\":\"SUCCEEDED\",\"declineCode\":null}");
        ChargeStatusOutcome okCharge = gw.getChargeStatus("pay-ref-1");
        assertEquals("merchantReference=pay-ref-1", lastQuery.get());
        assertEquals(ChargeStatusOutcome.Kind.SUCCEEDED, okCharge.kind());
        assertEquals("ch_get", okCharge.chargeId());

        nextBody.set("{\"chargeId\":\"ch_get\",\"status\":\"PENDING\",\"declineCode\":null}");
        assertEquals(ChargeStatusOutcome.Kind.PENDING, gw.getChargeStatus("pay-ref-1").kind());

        nextBody.set("{\"chargeId\":\"ch_get\",\"status\":\"DECLINED\",\"declineCode\":\"expired\"}");
        assertEquals("DECLINED:expired", gw.getChargeStatus("pay-ref-1").failureReason());

        nextStatus.set(404);
        assertEquals(ChargeStatusOutcome.Kind.NOT_FOUND, gw.getChargeStatus("pay-ref-1").kind());
        assertEquals(RefundStatusOutcome.Kind.NOT_FOUND, gw.getRefundStatus("ref-1").kind());

        nextStatus.set(503);
        assertEquals(ChargeStatusOutcome.Kind.TRANSIENT_ERROR, gw.getChargeStatus("pay-ref-1").kind());
        assertEquals(RefundStatusOutcome.Kind.TRANSIENT_ERROR, gw.getRefundStatus("ref-1").kind());

        nextStatus.set(200);
        nextBody.set("{\"refundId\":\"re_get\",\"status\":\"SUCCEEDED\"}");
        assertEquals(RefundStatusOutcome.Kind.SUCCEEDED, gw.getRefundStatus("ref-1").kind());
        nextBody.set("{\"refundId\":\"re_get\",\"status\":\"FAILED\"}");
        assertEquals(RefundStatusOutcome.Kind.FAILED, gw.getRefundStatus("ref-1").kind());
    }
}
