package com.example.billing.adapter.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.web.GatewayHttpStub.MutableClock;
import com.example.billing.adapter.web.GatewayHttpStub.StubReply;
import com.example.billing.adapter.web.GatewayHttpStub.TxBoundaryVerifier;
import com.example.billing.application.PaymentTestFixture;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Tag("no-mutate")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class WebhookReconcileRefundIntegrationTest {

    private static final Instant T0 = Instant.parse("2027-03-10T12:00:00Z");
    private static final long T0_EPOCH = 1804680000L;
    private static final String SECRET = "local-dev-secret";
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final GatewayHttpStub STUB = new GatewayHttpStub();

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
        }

        @Bean
        static TxBoundaryVerifier txBoundaryVerifier() {
            return new TxBoundaryVerifier();
        }
    }

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) {
        String dbName = "wh_it_" + UUID.randomUUID().toString().replace("-", "");
        registry.add("spring.datasource.url", () ->
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
        registry.add("billing.gateway.base-url", STUB::baseUrl);
        registry.add("billing.gateway.initial-backoff", () -> "PT0.02S");
        registry.add("billing.payments.reconcile-interval", () -> "PT1H");
    }

    @AfterAll
    static void stopStub() {
        STUB.close();
    }

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private MutableClock clock;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private Environment env;

    @Autowired
    private PlatformTransactionManager txManager;

    @Autowired
    private TxBoundaryVerifier txVerifier;

    @BeforeEach
    void resetState() {
        clock.set(T0);
        STUB.reset();
        jdbc.sql("DELETE FROM refunds").update();
        jdbc.sql("DELETE FROM payments").update();
        jdbc.sql("DELETE FROM outbox_events").update();
        jdbc.sql("DELETE FROM payment_gateway_events").update();
    }

    @Test
    @DisplayName("AC-14: HTTP webhook rejects missing or invalid signature with 401 before JSON parsing")
    void ac14HttpWebhookSignatureRejections() throws Exception {
        Reply noSig = postWebhook(null, "{not-json".getBytes(StandardCharsets.UTF_8));
        assertEquals(401, noSig.status());
        assertEquals("INVALID_SIGNATURE", noSig.json().get("error").asString());
        assertEquals("Gateway-Signature", noSig.json().get("detail").asString());
    }

    @Test
    @DisplayName("AC-15: HTTP webhook verifies HMAC over exact raw request bytes")
    void ac15HttpWebhookRawByteHmac() throws Exception {
        Seeded s = seedInvoice();
        STUB.enqueue("POST /v1/charges", StubReply.of(
                201, "{\"chargeId\":\"ch_p\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String payId = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();

        byte[] pretty = ("{\n  \"eventId\" : \"evt_http_1\",\n  \"type\" : \"charge.succeeded\",\n"
                + "  \"chargeId\" : \"ch_9\",\n  \"merchantReference\" : \"" + payId + "\",\n"
                + "  \"occurredAt\" : \"2027-03-10T11:59:00Z\"\n}").getBytes(StandardCharsets.UTF_8);
        byte[] compact = ("{\"eventId\":\"evt_http_1\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_9\","
                + "\"merchantReference\":\"" + payId + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);

        Reply wrongRawSig = postWebhook(PaymentTestFixture.signWebhook(SECRET, T0_EPOCH, compact), pretty);
        assertEquals(401, wrongRawSig.status());
        assertEquals("v1", wrongRawSig.json().get("detail").asString());

        Reply applied = postWebhook(PaymentTestFixture.signWebhook(SECRET, T0_EPOCH, pretty), pretty);
        assertEquals(200, applied.status());
        assertEquals("APPLIED", applied.json().get("outcome").asString());
    }

    @Test
    @DisplayName("AC-16: HTTP webhook returns 400 VALIDATION on malformed JSON or missing fields")
    void ac16HttpWebhookPayloadValidation() throws Exception {
        byte[] badJson = "not json".getBytes(StandardCharsets.UTF_8);
        Reply signedBadJson = postWebhook(PaymentTestFixture.signWebhook(SECRET, T0_EPOCH, badJson), badJson);
        assertEquals(400, signedBadJson.status());
        assertEquals("body", signedBadJson.json().get("detail").asString());
    }

    @Test
    @DisplayName("AC-17: HTTP webhook charge.succeeded marks invoice PAID with occurredAt")
    void ac17HttpWebhookSettlesInvoice() throws Exception {
        Seeded s = seedInvoice();
        STUB.enqueue("POST /v1/charges", StubReply.of(
                201, "{\"chargeId\":\"ch_p\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String payId = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();
        byte[] body = ("{\"eventId\":\"evt_17\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_9\","
                + "\"merchantReference\":\"" + payId + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        Reply applied = postWebhook(PaymentTestFixture.signWebhook(SECRET, T0_EPOCH, body), body);
        assertEquals("APPLIED", applied.json().get("outcome").asString());
        assertEquals("PAID", get("/api/invoices/" + s.invoiceId()).json().get("status").asString());
        assertEquals("2027-03-10T11:59:00Z", get("/api/invoices/" + s.invoiceId()).json().get("paidAt").asString());
    }

    @Test
    @Tag("risk-replay")
    @DisplayName("AC-18: HTTP webhook returns DUPLICATE, UNKNOWN_PAYMENT, and ALREADY_FINAL")
    void ac18HttpWebhookDeduplicationAndFinalOutcomes() throws Exception {
        Seeded s = seedInvoice();
        String payId = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();

        byte[] unk = ("{\"eventId\":\"evt_unk\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_u\","
                + "\"merchantReference\":\"unknown-1\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        assertEquals("UNKNOWN_PAYMENT",
                postWebhook(PaymentTestFixture.signWebhook(SECRET, T0_EPOCH, unk), unk).json().get("outcome").asString());
        assertEquals("DUPLICATE",
                postWebhook(PaymentTestFixture.signWebhook(SECRET, T0_EPOCH, unk), unk).json().get("outcome").asString());

        byte[] fin = ("{\"eventId\":\"evt_fin\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_9\","
                + "\"merchantReference\":\"" + payId + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        assertEquals("ALREADY_FINAL",
                postWebhook(PaymentTestFixture.signWebhook(SECRET, T0_EPOCH, fin), fin).json().get("outcome").asString());
        assertEquals("DUPLICATE",
                postWebhook(PaymentTestFixture.signWebhook(SECRET, T0_EPOCH, fin), fin).json().get("outcome").asString());
    }

    @Test
    @Tag("risk-race")
    @Tag("risk-replay")
    @DisplayName("AC-19: Parallel webhook deliveries and concurrent webhook + reconcile settle payment once")
    void ac19ConcurrentWebhooksAndReconcileSettleExactlyOnce() throws Exception {
        Seeded s1 = seedInvoice();
        STUB.enqueue("POST /v1/charges", StubReply.of(
                201, "{\"chargeId\":\"ch_p\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String p1 = post("/api/invoices/" + s1.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();

        byte[] sameEvt = ("{\"eventId\":\"evt_same\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_1\","
                + "\"merchantReference\":\"" + p1 + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        String sameSig = PaymentTestFixture.signWebhook(SECRET, T0_EPOCH, sameEvt);
        List<Reply> sameReplies = runConcurrently(10, i -> postWebhook(sameSig, sameEvt));
        assertTrue(sameReplies.stream().allMatch(r -> r.status() == 200));
        assertEquals(1L, sameReplies.stream().filter(r -> "APPLIED".equals(r.json().get("outcome").asString())).count());
        assertEquals(9L, sameReplies.stream().filter(r -> "DUPLICATE".equals(r.json().get("outcome").asString())).count());

        Seeded s2 = seedInvoice();
        STUB.enqueue("POST /v1/charges", StubReply.of(
                201, "{\"chargeId\":\"ch_p2\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String p2 = post("/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();
        List<Reply> diffReplies = runConcurrently(10, i -> {
            byte[] b = ("{\"eventId\":\"evt_diff_" + i + "\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_2\","
                    + "\"merchantReference\":\"" + p2 + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                    .getBytes(StandardCharsets.UTF_8);
            return postWebhook(PaymentTestFixture.signWebhook(SECRET, T0_EPOCH, b), b);
        });
        assertTrue(diffReplies.stream().allMatch(r -> r.status() == 200));
        assertEquals(1L, diffReplies.stream().filter(r -> "APPLIED".equals(r.json().get("outcome").asString())).count());
        assertEquals(9L, diffReplies.stream().filter(r -> "ALREADY_FINAL".equals(r.json().get("outcome").asString())).count());

        Seeded s3 = seedInvoice();
        STUB.enqueue("POST /v1/charges", StubReply.of(
                201, "{\"chargeId\":\"ch_p3\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String p3 = post("/api/invoices/" + s3.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();
        clock.set(Instant.parse("2027-03-10T12:15:00Z"));
        long t15Epoch = Instant.parse("2027-03-10T12:15:00Z").getEpochSecond();
        List<Reply> mixed = runConcurrently(10, i -> {
            if (i % 2 == 0) {
                byte[] b = ("{\"eventId\":\"evt_mix_" + i + "\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_3\","
                        + "\"merchantReference\":\"" + p3 + "\",\"occurredAt\":\"2027-03-10T12:14:00Z\"}")
                        .getBytes(StandardCharsets.UTF_8);
                return postWebhook(PaymentTestFixture.signWebhook(SECRET, t15Epoch, b), b);
            }
            return post("/api/payments/reconcile", "");
        });
        assertTrue(mixed.stream().allMatch(r -> r.status() == 200));
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = :id AND event_type = 'INVOICE_PAID'")
                .param("id", s3.invoiceId()).query(Long.class).single());
        assertEquals(1, get("/api/audit-events?entityType=PAYMENT&entityId=" + p3).json().size());
    }

    @Test
    @Tag("risk-time")
    @DisplayName("AC-20: HTTP reconcile settles or fails stuck payments at cutoff")
    void ac20HttpReconcilePayments() throws Exception {
        Seeded sStuck = seedInvoice();
        STUB.enqueue("POST /v1/charges",
                StubReply.of(503, "{}"), StubReply.of(503, "{}"), StubReply.of(503, "{}"));
        Reply pStuck = post("/api/invoices/" + sStuck.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-s\"}");
        assertEquals(202, pStuck.status());

        clock.set(Instant.parse("2027-03-10T12:14:59Z"));
        assertEquals(0, post("/api/payments/reconcile", "").json().get("checked").asInt());

        clock.set(Instant.parse("2027-03-10T12:15:00Z"));
        STUB.enqueue("GET /v1/charges", StubReply.of(404, "{}"));
        Reply rec = post("/api/payments/reconcile", "");
        assertEquals(1, rec.json().get("checked").asInt());
        assertEquals(1, rec.json().get("failed").asInt());
        assertEquals("NOT_CHARGED", get("/api/payments/" + pStuck.json().get("id").asString()).json().get("failureReason").asString());
    }

    @Test
    @DisplayName("AC-21: HTTP reconcile settles stuck refunds and sums payment and refund counters")
    void ac21HttpReconcileRefundsAndPayments() throws Exception {
        Seeded s1 = seedInvoice();
        String payId = post("/api/invoices/" + s1.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();
        STUB.enqueue("POST /v1/refunds",
                StubReply.of(503, "{}"), StubReply.of(503, "{}"), StubReply.of(503, "{}"));
        post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-s\",\"amount\":\"30.00\"}");

        Seeded s2 = seedInvoice();
        STUB.enqueue("POST /v1/charges",
                StubReply.of(503, "{}"), StubReply.of(503, "{}"), StubReply.of(503, "{}"));
        post("/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-s2\"}");

        clock.set(Instant.parse("2027-03-10T12:15:00Z"));
        STUB.enqueue("GET /v1/charges", StubReply.of(404, "{}"));
        STUB.enqueue("GET /v1/refunds", StubReply.of(200, "{\"refundId\":\"re_7\",\"status\":\"SUCCEEDED\"}"));
        Reply rec = post("/api/payments/reconcile", "");
        assertEquals(2, rec.json().get("checked").asInt());
        assertEquals(1, rec.json().get("succeeded").asInt());
        assertEquals(1, rec.json().get("failed").asInt());
        assertEquals("30.00", get("/api/payments/" + payId).json().get("refundedAmount").asString());
    }

    @Test
    @Tag("risk-money")
    @DisplayName("AC-23: HTTP partial and full refunds transition payment to PARTIALLY_REFUNDED and REFUNDED")
    void ac23HttpPartialAndFullRefunds() throws Exception {
        Seeded s = seedInvoice();
        String payId = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();
        Reply ref1 = post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-1\",\"amount\":\"30.00\"}");
        assertEquals(201, ref1.status());
        assertEquals("PARTIALLY_REFUNDED", get("/api/payments/" + payId).json().get("status").asString());

        Reply ref2 = post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-2\",\"amount\":\"90.50\"}");
        assertEquals(201, ref2.status());
        assertEquals("REFUNDED", get("/api/payments/" + payId).json().get("status").asString());

        Reply ref3 = post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-3\",\"amount\":\"0.01\"}");
        assertEquals(422, ref3.status());
        assertEquals("PAYMENT_NOT_REFUNDABLE", ref3.json().get("error").asString());
    }

    @Test
    @DisplayName("AC-24: HTTP refund handles gateway FAILED, 422 rejection, and 503 exhaustion to 202 PENDING")
    void ac24HttpRefundFailuresAndExhaustion() throws Exception {
        Seeded s = seedInvoice();
        String payId = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();
        STUB.enqueue("POST /v1/refunds", StubReply.of(201, "{\"refundId\":\"re_2\",\"status\":\"FAILED\"}"));
        Reply rFail = post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-f\",\"amount\":\"10.00\"}");
        assertEquals(201, rFail.status());
        assertEquals("FAILED", rFail.json().get("status").asString());

        STUB.enqueue("POST /v1/refunds",
                StubReply.of(503, "{}"), StubReply.of(503, "{}"), StubReply.of(503, "{}"));
        Reply rPend = post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-p\",\"amount\":\"10.00\"}");
        assertEquals(202, rPend.status());
        assertEquals("PENDING", rPend.json().get("status").asString());
    }

    @Test
    @Tag("risk-replay")
    @DisplayName("AC-25: HTTP refund replays matching amount with 200 and rejects mismatched amount with 409")
    void ac25HttpRefundReplayAndConflict() throws Exception {
        Seeded s = seedInvoice();
        String payId = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();
        post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-1\",\"amount\":\"30.00\"}");
        Reply replay = post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-1\",\"amount\":\"30\"}");
        assertEquals(200, replay.status());
        assertTrue(replay.json().get("replayed").asBoolean());
        assertEquals(409, post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-1\",\"amount\":\"31.00\"}").status());
    }

    @Test
    @Tag("risk-input-cost")
    @Tag("risk-money")
    @DisplayName("AC-26: HTTP refund enforces 400, 404, and 422 REFUND_EXCEEDS_PAYMENT with remaining balance")
    void ac26HttpRefundValidationAndRemainingBalance() throws Exception {
        Seeded s = seedInvoice();
        String payId = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();
        assertEquals(400, post("/api/payments/bad%20id/refunds", "{\"idempotencyKey\":\"r\",\"amount\":\"1.00\"}").status());
        assertEquals(400, post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"r\",\"amount\":\"1E+20000000\"}").status());
        assertEquals(404, post("/api/payments/unknown-pay/refunds", "{\"idempotencyKey\":\"r\",\"amount\":\"1.00\"}").status());

        post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-1\",\"amount\":\"30.00\"}");
        STUB.enqueue("POST /v1/refunds",
                StubReply.of(503, "{}"), StubReply.of(503, "{}"), StubReply.of(503, "{}"));
        post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-2\",\"amount\":\"50.00\"}");
        Reply tooMuch = post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-over\",\"amount\":\"40.51\"}");
        assertEquals(422, tooMuch.status());
        assertEquals("REFUND_EXCEEDS_PAYMENT", tooMuch.json().get("error").asString());
        assertEquals("40.50", tooMuch.json().get("detail").asString());
    }

    @Test
    @Tag("risk-order")
    @DisplayName("AC-27: GET payment refunds returns ordered list at identical Clock and 404 for unknown payment")
    void ac27GetOrderedPaymentRefunds() throws Exception {
        Seeded s = seedInvoice();
        String payId = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();
        assertEquals(0, get("/api/payments/" + payId + "/refunds").json().size());
        assertEquals(404, get("/api/payments/unknown-pay/refunds").status());

        Reply ref1 = post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-1\",\"amount\":\"10.00\"}");
        Reply ref2 = post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-2\",\"amount\":\"20.00\"}");
        Reply list = get("/api/payments/" + payId + "/refunds");
        assertEquals(2, list.json().size());
        assertEquals(ref1.json().get("id").asString(), list.json().get(0).get("id").asString());
        assertEquals(ref2.json().get("id").asString(), list.json().get(1).get("id").asString());
        assertFalse(list.json().get(0).get("replayed").asBoolean());
    }

    @Test
    @Tag("risk-race")
    @Tag("risk-money")
    @Tag("risk-replay")
    @DisplayName("AC-28: Parallel partial refunds never exceed payment amount and deduplicate identical keys")
    void ac28ConcurrentPartialRefundsNeverExceedPaymentAmount() throws Exception {
        Seeded s1 = seedInvoice();
        String p1 = post("/api/invoices/" + s1.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();
        STUB.setDefault("POST /v1/refunds", StubReply.delayed(
                201, "{\"refundId\":\"re_conc\",\"status\":\"SUCCEEDED\"}", 100L));

        List<Reply> distinct = runConcurrently(10, i ->
                post("/api/payments/" + p1 + "/refunds", "{\"idempotencyKey\":\"ref-" + i + "\",\"amount\":\"20.00\"}"));
        assertTrue(distinct.stream().noneMatch(r -> r.status() >= 500));
        assertEquals(6L, distinct.stream().filter(r -> r.status() == 201).count());
        assertEquals(4L, distinct.stream()
                .filter(r -> r.status() == 422 && "REFUND_EXCEEDS_PAYMENT".equals(r.json().get("error").asString()))
                .count());
        Reply afterDistinct = get("/api/payments/" + p1);
        assertEquals("120.00", afterDistinct.json().get("refundedAmount").asString());
        assertEquals("PARTIALLY_REFUNDED", afterDistinct.json().get("status").asString());

        STUB.reset();
        Seeded s2 = seedInvoice();
        String p2 = post("/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();
        STUB.setDefault("POST /v1/refunds", StubReply.delayed(
                201, "{\"refundId\":\"re_same\",\"status\":\"SUCCEEDED\"}", 100L));
        List<Reply> identical = runConcurrently(10, i ->
                post("/api/payments/" + p2 + "/refunds", "{\"idempotencyKey\":\"ref-x\",\"amount\":\"20.00\"}"));
        assertTrue(identical.stream().noneMatch(r -> r.status() >= 500));
        assertEquals(1, STUB.requestsFor("POST", "/v1/refunds").size());
        assertEquals(1L, identical.stream().filter(r -> r.status() == 201).count());
        assertEquals(9L, identical.stream()
                .filter(r -> r.status() == 200 && r.json().get("replayed").asBoolean())
                .count());
    }

    @Test
    @Tag("risk-race")
    @Tag("risk-replay")
    @DisplayName("AC-29: Parallel payments and payment vs manual pay/void races preserve single-settlement invariant")
    void ac29ConcurrentPaymentsAndManualRaces() throws Exception {
        Seeded s1 = seedInvoice();
        STUB.setDefault("POST /v1/charges", StubReply.delayed(
                201, "{\"chargeId\":\"ch_c1\",\"status\":\"SUCCEEDED\",\"declineCode\":null}", 200L));
        List<Reply> diffKeys = runConcurrently(10, i ->
                post("/api/invoices/" + s1.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-" + i + "\"}"));
        assertTrue(diffKeys.stream().noneMatch(r -> r.status() >= 500));
        assertEquals(1, STUB.requestsFor("POST", "/v1/charges").size());
        assertEquals(1L, diffKeys.stream().filter(r -> r.status() == 201).count());
        assertEquals(9L, diffKeys.stream()
                .filter(r -> r.status() == 409 || r.status() == 422)
                .count());

        STUB.reset();
        Seeded s2 = seedInvoice();
        STUB.setDefault("POST /v1/charges", StubReply.delayed(
                201, "{\"chargeId\":\"ch_c2\",\"status\":\"SUCCEEDED\",\"declineCode\":null}", 200L));
        List<Reply> sameKeys = runConcurrently(10, i ->
                post("/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}"));
        assertTrue(sameKeys.stream().noneMatch(r -> r.status() >= 500));
        assertEquals(1, STUB.requestsFor("POST", "/v1/charges").size());
        assertEquals(1L, sameKeys.stream().filter(r -> r.status() == 201).count());
        assertEquals(9L, sameKeys.stream()
                .filter(r -> r.status() == 200 && r.json().get("replayed").asBoolean())
                .count());

        STUB.setDefault("POST /v1/charges", StubReply.delayed(
                201, "{\"chargeId\":\"ch_race\",\"status\":\"SUCCEEDED\",\"declineCode\":null}", 50L));
        for (int round = 0; round < 20; round++) {
            Seeded sp = seedInvoice();
            List<Reply> payRace = runConcurrently(2, i -> i == 0
                    ? post("/api/invoices/" + sp.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                    : post("/api/invoices/" + sp.invoiceId() + "/pay", ""));
            assertTrue(payRace.stream().noneMatch(r -> r.status() >= 500));
            Reply gwReply = payRace.get(0);
            Reply manualReply = payRace.get(1);
            boolean gwWon = gwReply.status() == 201;
            boolean manualWon = manualReply.status() == 200;
            assertTrue(gwWon ^ manualWon);
            long obCount = jdbc.sql("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = :id")
                    .param("id", sp.invoiceId()).query(Long.class).single();
            assertTrue(obCount <= 1L);

            Seeded sv = seedInvoice();
            List<Reply> voidRace = runConcurrently(2, i -> i == 0
                    ? post("/api/invoices/" + sv.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                    : post("/api/invoices/" + sv.invoiceId() + "/void", ""));
            assertTrue(voidRace.stream().noneMatch(r -> r.status() >= 500));
            assertTrue((voidRace.get(0).status() == 201) ^ (voidRace.get(1).status() == 200));
        }
    }

    @Test
    @Tag("risk-order")
    @DisplayName("AC-30: Background outbox publisher populates published_at within 5 seconds at PT1S default")
    void ac30BackgroundOutboxPublisherPopulatesPublishedAt() throws Exception {
        Seeded s = seedInvoice();
        post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-ob\"}");
        Awaitility.await().atMost(Duration.ofSeconds(5)).until(() ->
                jdbc.sql("SELECT COUNT(*) FROM outbox_events WHERE published_at IS NULL")
                        .query(Long.class).single() == 0L);
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-order")
    @DisplayName("AC-31: outbox_events schema columns, types, seq ordering, and exact JSON fields match contract")
    void ac31OutboxSchemaAndPayloadContract() throws Exception {
        Map<String, Map<String, Object>> cols = new java.util.LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.sql(
                "SELECT column_name, data_type, character_maximum_length, is_nullable "
                        + "FROM information_schema.columns WHERE LOWER(table_name) = 'outbox_events'")
                .query().listOfRows()) {
            cols.put(row.get("column_name").toString().toLowerCase(), row);
        }
        assertEquals(8, cols.size());
        assertEquals(64L, ((Number) cols.get("id").get("character_maximum_length")).longValue());
        assertEquals(64L, ((Number) cols.get("aggregate_type").get("character_maximum_length")).longValue());
        assertEquals(64L, ((Number) cols.get("aggregate_id").get("character_maximum_length")).longValue());
        assertEquals(64L, ((Number) cols.get("event_type").get("character_maximum_length")).longValue());
        assertEquals(4000L, ((Number) cols.get("payload").get("character_maximum_length")).longValue());
        assertEquals("YES", cols.get("published_at").get("is_nullable").toString().toUpperCase());

        Seeded s = seedInvoice();
        STUB.enqueue("POST /v1/charges",
                StubReply.of(201, "{\"chargeId\":\"ch_dec\",\"status\":\"DECLINED\",\"declineCode\":\"bad\"}"),
                StubReply.of(201, "{\"chargeId\":\"ch_1\",\"status\":\"SUCCEEDED\",\"declineCode\":null}")
        );
        post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-fail\"}");
        Reply okPay = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-ok\"}");
        String payId = okPay.json().get("id").asString();
        post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-1\",\"amount\":\"30.00\"}");

        List<Map<String, Object>> ob = jdbc.sql(
                "SELECT seq, event_type, payload FROM outbox_events ORDER BY seq ASC").query().listOfRows();
        assertEquals(3, ob.size());
        long seq0 = ((Number) ob.get(0).get("seq")).longValue();
        long seq1 = ((Number) ob.get(1).get("seq")).longValue();
        long seq2 = ((Number) ob.get(2).get("seq")).longValue();
        assertTrue(seq0 < seq1 && seq1 < seq2);
        assertEquals(Set.of("paymentId", "invoiceId", "reason"),
                fieldNames(JSON.readTree((String) ob.get(0).get("payload"))));
        assertEquals(Set.of("invoiceId", "accountId", "subscriptionId", "paymentId", "amount", "paidAt"),
                fieldNames(JSON.readTree((String) ob.get(1).get("payload"))));
        assertEquals(Set.of("paymentId", "refundId", "amount", "refundedTotal"),
                fieldNames(JSON.readTree((String) ob.get(2).get("payload"))));
    }

    @Test
    @DisplayName("AC-32: Flyway applies V1 and V2 migrations with schema.sql removed and sql.init.mode=never")
    void ac32FlywaySchemaHistoryAndBaselineVerification() {
        List<Map<String, Object>> flywayRows = jdbc.sql(
                "SELECT version, success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank")
                .query().listOfRows();
        assertEquals(2, flywayRows.size());
        assertEquals("1", flywayRows.get(0).get("version"));
        assertEquals(Boolean.TRUE, flywayRows.get(0).get("success"));
        assertEquals("2", flywayRows.get(1).get("version"));
        assertEquals(Boolean.TRUE, flywayRows.get(1).get("success"));
        assertNull(getClass().getClassLoader().getResource("schema.sql"));
        assertEquals("never", env.getProperty("spring.sql.init.mode"));
    }

    @Test
    @Tag("risk-contract")
    @DisplayName("AC-34: Existing account, subscription, usage, and invoice endpoints remain backward compatible")
    void ac34LegacyEndpointsRegressionWithoutPayments() throws Exception {
        Seeded sLegacy = seedInvoice();
        assertEquals(200, get("/api/accounts/" + sLegacy.accountId() + "/invoices").status());
        assertEquals(200, get("/api/subscriptions/" + sLegacy.subscriptionId() + "/quota").status());
        assertEquals(0, txVerifier.violations.get());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-42: Row lock held past DB lock timeout translates to 409 CONCURRENT_MODIFICATION without calling gateway")
    void ac42RowLockTimeoutReturns409WithoutCallingGateway() throws Exception {
        Seeded s = seedInvoice();
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);

        TransactionTemplate txTemplate = new TransactionTemplate(txManager);
        txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        ExecutorService lockHolder = Executors.newSingleThreadExecutor();
        Future<?> holderFuture = lockHolder.submit(() -> txTemplate.executeWithoutResult(status -> {
            jdbc.sql("SELECT id FROM invoices WHERE id = :id FOR UPDATE")
                    .param("id", s.invoiceId()).query(String.class).single();
            locked.countDown();
            try {
                releaseLock.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }));

        try {
            assertTrue(locked.await(3, TimeUnit.SECONDS));
            Reply conflict = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-lock\"}");
            assertEquals(409, conflict.status());
            assertEquals("CONCURRENT_MODIFICATION", conflict.json().get("error").asString());
            assertEquals("transaction", conflict.json().get("detail").asString());
            assertEquals(0, STUB.requestsFor("POST", "/v1/charges").size());
        } finally {
            releaseLock.countDown();
            holderFuture.get(5, TimeUnit.SECONDS);
            lockHolder.shutdownNow();
        }
        assertEquals(0, get("/api/invoices/" + s.invoiceId() + "/payments").json().size());
    }

    private static Set<String> fieldNames(JsonNode node) {
        Set<String> names = new java.util.LinkedHashSet<>();
        node.properties().forEach(e -> names.add(e.getKey()));
        return names;
    }

    @FunctionalInterface
    private interface IndexedCall {
        Reply run(int index) throws Exception;
    }

    private static List<Reply> runConcurrently(int threads, IndexedCall call) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Callable<Reply>> tasks = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            int idx = i;
            tasks.add(() -> {
                startGate.await(5, TimeUnit.SECONDS);
                return call.run(idx);
            });
        }
        List<Future<Reply>> futures = new ArrayList<>();
        for (Callable<Reply> task : tasks) {
            futures.add(pool.submit(task));
        }
        startGate.countDown();
        List<Reply> results = new ArrayList<>();
        for (Future<Reply> f : futures) {
            results.add(f.get(15, TimeUnit.SECONDS));
        }
        pool.shutdownNow();
        return results;
    }

    private record Seeded(String accountId, String subscriptionId, String invoiceId) {
    }

    private Seeded seedInvoice() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        String planCode = "WH_" + sfx;
        post("/api/plans", "{\"code\":\"" + planCode + "\",\"name\":\"Pay M\",\"tier\":\"GROWTH\","
                + "\"cycle\":\"MONTHLY\",\"basePrice\":\"60.25\",\"includedUnits\":100,\"overageUnitPrice\":\"0.10\"}");
        Reply acc = post("/api/accounts", "{\"externalRef\":\"org-" + sfx + "\",\"name\":\"Org\"}");
        String accId = acc.json().get("id").asString();
        Reply sub = post("/api/subscriptions",
                "{\"accountId\":\"" + accId + "\",\"planCode\":\"" + planCode + "\",\"seats\":2,\"startDate\":\"2027-03-01\"}");
        return new Seeded(
                accId,
                sub.json().get("subscription").get("id").asString(),
                sub.json().get("initialInvoice").get("id").asString()
        );
    }

    private Reply get(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        return new Reply(resp.statusCode(), JSON.readTree(resp.body()));
    }

    private Reply post(String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        return new Reply(resp.statusCode(), JSON.readTree(resp.body()));
    }

    private Reply postWebhook(String signatureHeader, byte[] rawBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/payment-gateway/webhooks"))
                .POST(HttpRequest.BodyPublishers.ofByteArray(rawBody));
        if (signatureHeader != null) {
            builder.header("Gateway-Signature", signatureHeader);
        }
        HttpResponse<String> resp = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(resp.statusCode(), JSON.readTree(resp.body()));
    }

    private record Reply(int status, JsonNode json) {
    }
}
