package com.example.billing.adapter.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.web.GatewayHttpStub.MutableClock;
import com.example.billing.adapter.web.GatewayHttpStub.RecordedRequest;
import com.example.billing.adapter.web.GatewayHttpStub.StubReply;
import com.example.billing.adapter.web.GatewayHttpStub.TxBoundaryVerifier;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Tag("no-mutate")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PaymentGatewayIntegrationTest {

    private static final Instant T0 = Instant.parse("2027-03-10T12:00:00Z");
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
        String dbName = "pay_it_" + UUID.randomUUID().toString().replace("-", "");
        registry.add("spring.datasource.url", () ->
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
        registry.add("billing.gateway.base-url", STUB::baseUrl);
        registry.add("billing.gateway.read-timeout", () -> "PT5S");
        registry.add("billing.gateway.initial-backoff", () -> "PT0.02S");
        registry.add("billing.payments.reconcile-interval", () -> "PT1H");
        registry.add("billing.outbox.publish-interval", () -> "PT1H");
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
    @DisplayName("AC-1: End-to-end payment settles invoice and writes outbox and audit")
    void ac1EndToEndPaymentSuccess() throws Exception {
        Seeded s = seedInvoice();

        Reply r = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        assertEquals(201, r.status());
        String payId = r.json().get("id").asString();
        assertEquals(s.invoiceId(), r.json().get("invoiceId").asString());
        assertEquals(s.accountId(), r.json().get("accountId").asString());
        assertEquals("120.50", r.json().get("amount").asString());
        assertEquals("0.00", r.json().get("refundedAmount").asString());
        assertEquals("SUCCEEDED", r.json().get("status").asString());
        assertEquals("ch_1", r.json().get("chargeId").asString());
        assertTrue(r.json().get("failureReason").isNull());
        assertEquals(1, r.json().get("attempts").asInt());
        assertEquals("2027-03-10T12:00:00Z", r.json().get("createdAt").asString());
        assertEquals("2027-03-10T12:00:00Z", r.json().get("updatedAt").asString());
        assertFalse(r.json().get("replayed").asBoolean());

        List<RecordedRequest> gwReqs = STUB.requestsFor("POST", "/v1/charges");
        assertEquals(1, gwReqs.size());
        assertEquals(payId, gwReqs.get(0).idempotencyKey());
        assertTrue(gwReqs.get(0).contentType().startsWith("application/json"));
        JsonNode gwBody = JSON.readTree(gwReqs.get(0).body());
        assertEquals(payId, gwBody.get("merchantReference").asString());
        assertEquals("120.50", gwBody.get("amount").asString());
        assertEquals("USD", gwBody.get("currency").asString());
        assertEquals("Invoice " + s.invoiceId(), gwBody.get("description").asString());

        Reply inv = get("/api/invoices/" + s.invoiceId());
        assertEquals("PAID", inv.json().get("status").asString());
        assertEquals("2027-03-10T12:00:00Z", inv.json().get("paidAt").asString());

        List<Map<String, Object>> outboxRows = jdbc.sql(
                "SELECT aggregate_type, aggregate_id, event_type, payload FROM outbox_events").query().listOfRows();
        assertEquals(1, outboxRows.size());
        assertEquals("INVOICE", outboxRows.get(0).get("aggregate_type"));
        assertEquals(s.invoiceId(), outboxRows.get(0).get("aggregate_id"));
        assertEquals("INVOICE_PAID", outboxRows.get(0).get("event_type"));
        JsonNode obPayload = JSON.readTree((String) outboxRows.get(0).get("payload"));
        assertEquals(s.invoiceId(), obPayload.get("invoiceId").asString());
        assertEquals(s.accountId(), obPayload.get("accountId").asString());
        assertEquals(s.subscriptionId(), obPayload.get("subscriptionId").asString());
        assertEquals(payId, obPayload.get("paymentId").asString());
        assertEquals("120.50", obPayload.get("amount").asString());
        assertEquals("2027-03-10T12:00:00Z", obPayload.get("paidAt").asString());

        Reply payAudit = get("/api/audit-events?entityType=PAYMENT&entityId=" + payId);
        assertEquals(1, payAudit.json().size());
        assertEquals("PAYMENT_SUCCEEDED", payAudit.json().get(0).get("eventType").asString());
    }

    @Test
    @Tag("risk-replay")
    @DisplayName("AC-10: Replaying payment key over HTTP returns 200 without new gateway call")
    void ac10PaymentHttpReplay() throws Exception {
        Seeded s = seedInvoice();
        Reply first = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        String payId = first.json().get("id").asString();
        Reply replay = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\" pay-1 \"}");
        assertEquals(200, replay.status());
        assertEquals(payId, replay.json().get("id").asString());
        assertTrue(replay.json().get("replayed").asBoolean());
        assertEquals(1, STUB.requestsFor("POST", "/v1/charges").size());
        assertEquals(1L, jdbc.sql("SELECT COUNT(*) FROM outbox_events").query(Long.class).single());
    }

    @Test
    @DisplayName("AC-3: Gateway 201 PENDING returns 202 with chargeId and leaves invoice OPEN")
    void ac3GatewayPendingReturns202() throws Exception {
        Seeded s1 = seedInvoice();
        STUB.enqueue("POST /v1/charges", StubReply.of(
                201, "{\"chargeId\":\"ch_2\",\"status\":\"PENDING\",\"declineCode\":null}"));
        Reply rPend = post("/api/invoices/" + s1.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        assertEquals(202, rPend.status());
        assertEquals("PENDING", rPend.json().get("status").asString());
        assertEquals("ch_2", rPend.json().get("chargeId").asString());
        assertEquals(1, rPend.json().get("attempts").asInt());
        assertEquals("OPEN", get("/api/invoices/" + s1.invoiceId()).json().get("status").asString());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM outbox_events").query(Long.class).single());
    }

    @Test
    @Tag("risk-state")
    @DisplayName("AC-4: Gateway 201 DECLINED marks payment FAILED and permits new attempt")
    void ac4GatewayDeclinedAllowsNewAttempt() throws Exception {
        Seeded s2 = seedInvoice();
        STUB.enqueue("POST /v1/charges",
                StubReply.of(201, "{\"chargeId\":\"ch_3\",\"status\":\"DECLINED\",\"declineCode\":\"insufficient_funds\"}"),
                StubReply.of(201, "{\"chargeId\":\"ch_ok\",\"status\":\"SUCCEEDED\",\"declineCode\":null}")
        );
        Reply rDec = post("/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        assertEquals(201, rDec.status());
        assertEquals("FAILED", rDec.json().get("status").asString());
        assertEquals("DECLINED:insufficient_funds", rDec.json().get("failureReason").asString());
        assertEquals("OPEN", get("/api/invoices/" + s2.invoiceId()).json().get("status").asString());
        Reply decReplay = post("/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        assertEquals(200, decReplay.status());
        assertTrue(decReplay.json().get("replayed").asBoolean());

        Reply rRetry = post("/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-2\"}");
        assertEquals(201, rRetry.status());
        assertEquals("SUCCEEDED", rRetry.json().get("status").asString());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-5: Gateway 422 rejection marks payment FAILED without retries")
    void ac5Gateway422Rejection() throws Exception {
        Seeded s3 = seedInvoice();
        STUB.enqueue("POST /v1/charges", StubReply.of(422, "{\"error\":\"bad\"}"));
        Reply r422 = post("/api/invoices/" + s3.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        assertEquals(201, r422.status());
        assertEquals("FAILED", r422.json().get("status").asString());
        assertEquals("GATEWAY_REJECTED:422", r422.json().get("failureReason").asString());
        assertEquals(1, r422.json().get("attempts").asInt());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-6: Transient 503 and 429 retry with identical Idempotency-Key and body")
    void ac6Transient503And429RetryRecovery() throws Exception {
        Seeded s1 = seedInvoice();
        STUB.enqueue("POST /v1/charges",
                StubReply.of(503, "{}"),
                StubReply.of(429, "{}"),
                StubReply.of(201, "{\"chargeId\":\"ch_rec\",\"status\":\"SUCCEEDED\",\"declineCode\":null}")
        );
        Reply recovered = post("/api/invoices/" + s1.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        assertEquals(201, recovered.status());
        assertEquals("SUCCEEDED", recovered.json().get("status").asString());
        assertEquals(3, recovered.json().get("attempts").asInt());
        List<RecordedRequest> reqs = STUB.requestsFor("POST", "/v1/charges");
        assertEquals(3, reqs.size());
        assertEquals(reqs.get(0).idempotencyKey(), reqs.get(1).idempotencyKey());
        assertEquals(reqs.get(0).idempotencyKey(), reqs.get(2).idempotencyKey());
        assertEquals(reqs.get(0).body(), reqs.get(2).body());
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-7: Persistent 503 exhausts 3 attempts and returns 202 PENDING")
    void ac7Persistent503ExhaustsTo202Pending() throws Exception {
        Seeded s2 = seedInvoice();
        STUB.setDefault("POST /v1/charges", StubReply.of(503, "{}"));
        Reply exhausted = post("/api/invoices/" + s2.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        assertEquals(202, exhausted.status());
        assertEquals("PENDING", exhausted.json().get("status").asString());
        assertTrue(exhausted.json().get("chargeId").isNull());
        assertEquals(3, exhausted.json().get("attempts").asInt());
        assertEquals(3, STUB.requestsFor("POST", "/v1/charges").size());
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = :id")
                .param("id", s2.invoiceId()).query(Long.class).single());
    }

    @Test
    @DisplayName("AC-9: In-flight gateway call does not block reads, replays, or 409 conflict checks")
    void ac9InFlightGatewayConcurrentBehavior() throws Exception {
        Seeded s = seedInvoice();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        STUB.enqueue("POST /v1/charges", StubReply.held(
                201, "{\"chargeId\":\"ch_held\",\"status\":\"SUCCEEDED\",\"declineCode\":null}", entered, release));

        CompletableFuture<Reply> inFlight = CompletableFuture.supplyAsync(() -> {
            try {
                return post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });

        assertTrue(entered.await(3, TimeUnit.SECONDS));

        Reply list = get("/api/invoices/" + s.invoiceId() + "/payments");
        assertEquals(200, list.status());
        assertEquals(1, list.json().size());
        String pendingId = list.json().get(0).get("id").asString();
        assertEquals("PENDING", list.json().get(0).get("status").asString());
        assertEquals(0, list.json().get(0).get("attempts").asInt());
        assertTrue(list.json().get(0).get("chargeId").isNull());

        Reply manualPay = post("/api/invoices/" + s.invoiceId() + "/pay", "");
        assertEquals(409, manualPay.status());
        assertEquals("PAYMENT_IN_PROGRESS", manualPay.json().get("error").asString());
        assertEquals(pendingId, manualPay.json().get("detail").asString());

        Reply otherKey = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-2\"}");
        assertEquals(409, otherKey.status());
        assertEquals("PAYMENT_IN_PROGRESS", otherKey.json().get("error").asString());

        Reply sameKey = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        assertEquals(200, sameKey.status());
        assertEquals("PENDING", sameKey.json().get("status").asString());
        assertTrue(sameKey.json().get("replayed").asBoolean());
        assertEquals(1, STUB.requestsFor("POST", "/v1/charges").size());

        release.countDown();
        Reply finished = inFlight.get(5, TimeUnit.SECONDS);
        assertEquals(201, finished.status());
        assertEquals("SUCCEEDED", finished.json().get("status").asString());
    }

    @Test
    @DisplayName("AC-35: Every gateway charge, refund, and status call executes outside active DB transaction")
    void ac35GatewayCallsExecuteOutsideDbTransaction() throws Exception {
        int before = txVerifier.verifiedCalls.get();
        Seeded s = seedInvoice();
        Reply paid = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-tx\"}");
        String payId = paid.json().get("id").asString();
        post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-tx\",\"amount\":\"10.00\"}");

        Seeded sStuck = seedInvoice();
        STUB.enqueue("POST /v1/charges",
                StubReply.of(503, "{}"), StubReply.of(503, "{}"), StubReply.of(503, "{}"));
        post("/api/invoices/" + sStuck.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-st\"}");
        STUB.enqueue("POST /v1/refunds",
                StubReply.of(503, "{}"), StubReply.of(503, "{}"), StubReply.of(503, "{}"));
        post("/api/payments/" + payId + "/refunds", "{\"idempotencyKey\":\"ref-st\",\"amount\":\"10.00\"}");

        clock.set(T0.plusSeconds(1000));
        post("/api/payments/reconcile", "");

        assertTrue(txVerifier.verifiedCalls.get() >= before + 10);
        assertEquals(0, txVerifier.violations.get());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-state")
    @DisplayName("AC-11: HTTP payment creation returns 400, 404, 409, and 422 in required order")
    void ac11HttpPaymentValidationAndRefusalCodes() throws Exception {
        Seeded s = seedInvoice();
        assertEquals(400, post("/api/invoices/bad%20id/payments", "{}").status());
        assertEquals("invoiceId", post("/api/invoices/bad%20id/payments", "{}").json().get("detail").asString());
        assertEquals("body", post("/api/invoices/" + s.invoiceId() + "/payments", "{broken").json().get("detail").asString());
        assertEquals("idempotencyKey", post("/api/invoices/" + s.invoiceId() + "/payments", "{}").json().get("detail").asString());
        assertEquals(404, post("/api/invoices/unknown-inv/payments", "{\"idempotencyKey\":\"p1\"}").status());

        STUB.enqueue("POST /v1/charges", StubReply.of(
                201, "{\"chargeId\":\"ch_p\",\"status\":\"PENDING\",\"declineCode\":null}"));
        post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        assertEquals(409, post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-2\"}").status());

        Seeded sPaid = seedInvoice();
        post("/api/invoices/" + sPaid.invoiceId() + "/pay", "");
        Reply notOpen = post("/api/invoices/" + sPaid.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-3\"}");
        assertEquals(422, notOpen.status());
        assertEquals("INVOICE_NOT_OPEN", notOpen.json().get("error").asString());
    }

    @Test
    @Tag("risk-order")
    @DisplayName("AC-12: GET payment and invoice payment list preserve creation order at identical Clock")
    void ac12GetPaymentAndOrderedInvoicePaymentsList() throws Exception {
        Seeded s = seedInvoice();
        Reply emptyList = get("/api/invoices/" + s.invoiceId() + "/payments");
        assertEquals(200, emptyList.status());
        assertEquals(0, emptyList.json().size());

        STUB.enqueue("POST /v1/charges",
                StubReply.of(201, "{\"chargeId\":\"ch_f\",\"status\":\"DECLINED\",\"declineCode\":\"no\"}"),
                StubReply.of(201, "{\"chargeId\":\"ch_ok\",\"status\":\"SUCCEEDED\",\"declineCode\":null}")
        );
        Reply p1 = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
        Reply p2 = post("/api/invoices/" + s.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-2\"}");

        Reply singleRead = get("/api/payments/" + p2.json().get("id").asString());
        assertEquals(200, singleRead.status());
        assertFalse(singleRead.json().get("replayed").asBoolean());

        Reply ordered = get("/api/invoices/" + s.invoiceId() + "/payments");
        assertEquals(2, ordered.json().size());
        assertEquals(p1.json().get("id").asString(), ordered.json().get(0).get("id").asString());
        assertEquals(p2.json().get("id").asString(), ordered.json().get(1).get("id").asString());
        assertFalse(ordered.json().get(0).get("replayed").asBoolean());
        assertFalse(ordered.json().get(1).get("replayed").asBoolean());

        assertEquals(404, get("/api/payments/unknown-pay").status());
        assertEquals(404, get("/api/invoices/unknown-inv/payments").status());
        assertEquals("paymentId", get("/api/payments/bad%20id").json().get("detail").asString());
        assertEquals("invoiceId", get("/api/invoices/bad%20id/payments").json().get("detail").asString());
    }

    @Test
    @Tag("risk-state")
    @Tag("risk-contract")
    @DisplayName("AC-13: Manual HTTP pay and void reject PENDING payment with 409 and work normally otherwise")
    void ac13ManualHttpPayAndVoid() throws Exception {
        Seeded sPend = seedInvoice();
        STUB.enqueue("POST /v1/charges", StubReply.of(
                201, "{\"chargeId\":\"ch_p\",\"status\":\"PENDING\",\"declineCode\":null}"));
        String pendId = post("/api/invoices/" + sPend.invoiceId() + "/payments", "{\"idempotencyKey\":\"pay-1\"}")
                .json().get("id").asString();
        Reply payBlocked = post("/api/invoices/" + sPend.invoiceId() + "/pay", "");
        assertEquals(409, payBlocked.status());
        assertEquals(pendId, payBlocked.json().get("detail").asString());
        Reply voidBlocked = post("/api/invoices/" + sPend.invoiceId() + "/void", "");
        assertEquals(409, voidBlocked.status());
        assertEquals(pendId, voidBlocked.json().get("detail").asString());

        Seeded sManual = seedInvoice();
        long obBefore = jdbc.sql("SELECT COUNT(*) FROM outbox_events").query(Long.class).single();
        Reply manualPaid = post("/api/invoices/" + sManual.invoiceId() + "/pay", "");
        assertEquals(200, manualPaid.status());
        assertEquals("PAID", manualPaid.json().get("status").asString());
        assertEquals(obBefore, jdbc.sql("SELECT COUNT(*) FROM outbox_events").query(Long.class).single());
        assertEquals(422, post("/api/invoices/" + sManual.invoiceId() + "/pay", "").status());

        Seeded sVoid = seedInvoice();
        Reply manualVoid = post("/api/invoices/" + sVoid.invoiceId() + "/void", "");
        assertEquals(200, manualVoid.status());
        assertEquals("VOID", manualVoid.json().get("status").asString());
    }

    private record Seeded(String accountId, String subscriptionId, String invoiceId) {
    }

    private Seeded seedInvoice() throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        String planCode = "PAYM_" + sfx;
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

    private record Reply(int status, JsonNode json) {
    }
}
