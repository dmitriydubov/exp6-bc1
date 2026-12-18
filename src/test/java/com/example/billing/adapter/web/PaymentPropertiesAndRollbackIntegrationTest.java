package com.example.billing.adapter.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.example.billing.adapter.web.GatewayHttpStub.MutableClock;
import com.example.billing.adapter.web.GatewayHttpStub.StubReply;
import com.example.billing.application.AuditEventRepository;
import com.example.billing.application.PaymentTestFixture;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Properties;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Tag("no-mutate")
class PaymentPropertiesAndRollbackIntegrationTest {

    private static final Instant T0 = Instant.parse("2027-03-10T12:00:00Z");
    private static final long T0_EPOCH = 1804680000L;
    private static final String SECRET = "local-dev-secret";
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final GatewayHttpStub STUB = new GatewayHttpStub();
    private static final int CLOSED_PORT = findClosedPort();

    private static int findClosedPort() {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    @TestConfiguration
    static class ClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock();
        }
    }

    @AfterAll
    static void closeStub() {
        STUB.close();
    }

    @Test
    @DisplayName("AC-33: application.properties contains all required defaults and webhook secret placeholder")
    void ac33ApplicationPropertiesFileDefaults() throws Exception {
        Path file = Path.of("src/main/resources/application.properties");
        String raw = Files.readString(file);
        assertTrue(raw.contains("billing.gateway.webhook-secret=${BILLING_GATEWAY_WEBHOOK_SECRET:local-dev-secret}"));

        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            props.load(in);
        }
        assertEquals("never", props.getProperty("spring.sql.init.mode"));
        assertEquals("http://localhost:8099", props.getProperty("billing.gateway.base-url"));
        assertEquals("PT1S", props.getProperty("billing.gateway.connect-timeout"));
        assertEquals("PT2S", props.getProperty("billing.gateway.read-timeout"));
        assertEquals("3", props.getProperty("billing.gateway.max-attempts"));
        assertEquals("PT0.2S", props.getProperty("billing.gateway.initial-backoff"));
        assertEquals("USD", props.getProperty("billing.gateway.currency"));
        assertEquals("PT5M", props.getProperty("billing.gateway.signature-tolerance"));
        assertEquals("PT15M", props.getProperty("billing.payments.stuck-after"));
        assertEquals("PT1M", props.getProperty("billing.payments.reconcile-interval"));
        assertEquals("PT1S", props.getProperty("billing.outbox.publish-interval"));
    }

    @Nested
    @Import(ClockConfig.class)
    @SpringBootTest(
            webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {
                    "billing.payments.reconcile-interval=PT0.2S",
                    "billing.payments.stuck-after=PT1M",
                    "billing.gateway.initial-backoff=PT0.01S",
                    "billing.outbox.publish-interval=PT1H"
            }
    )
    class ScheduledReconcileFastContext {

        @DynamicPropertySource
        static void registerProps(DynamicPropertyRegistry registry) {
            String db = "sched_fast_" + UUID.randomUUID().toString().replace("-", "");
            registry.add("spring.datasource.url", () ->
                    "jdbc:h2:mem:" + db + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
            registry.add("billing.gateway.base-url", STUB::baseUrl);
        }

        @Value("${local.server.port}")
        int port;

        @Autowired
        MutableClock clock;

        @Test
        @DisplayName("AC-22: Scheduled background reconciliation settles stuck payment automatically")
        void ac22BackgroundSchedulerSettlesStuckPayment() throws Exception {
            STUB.reset();
            clock.set(T0);
            String invId = seedInvoice(port);
            STUB.enqueue("POST /v1/charges",
                    StubReply.of(503, "{}"), StubReply.of(503, "{}"), StubReply.of(503, "{}"));
            Reply created = post(port, "/api/invoices/" + invId + "/payments", "{\"idempotencyKey\":\"pay-bg\"}");
            assertEquals(202, created.status());
            String payId = created.json().get("id").asString();

            STUB.setDefault("GET /v1/charges", StubReply.of(
                    200, "{\"chargeId\":\"ch_sched\",\"status\":\"SUCCEEDED\",\"declineCode\":null}"));
            clock.set(T0.plus(Duration.ofMinutes(2)));

            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() ->
                    "SUCCEEDED".equals(get(port, "/api/payments/" + payId).json().get("status").asString())
                            && "PAID".equals(get(port, "/api/invoices/" + invId).json().get("status").asString()));
        }
    }

    @Nested
    @Import(ClockConfig.class)
    @SpringBootTest(
            webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {
                    "billing.payments.reconcile-interval=PT1H",
                    "billing.payments.stuck-after=PT1M",
                    "billing.gateway.read-timeout=PT0.3S",
                    "billing.gateway.signature-tolerance=PT1M",
                    "billing.gateway.initial-backoff=PT0.02S",
                    "billing.outbox.publish-interval=PT1H"
            }
    )
    class TimeoutToleranceAndInitialDelayContext {

        @DynamicPropertySource
        static void registerProps(DynamicPropertyRegistry registry) {
            String db = "timeout_ctx_" + UUID.randomUUID().toString().replace("-", "");
            registry.add("spring.datasource.url", () ->
                    "jdbc:h2:mem:" + db + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
            registry.add("billing.gateway.base-url", STUB::baseUrl);
        }

        @Value("${local.server.port}")
        int port;

        @Autowired
        MutableClock clock;

        @Test
        @Tag("risk-infra-errors")
        @DisplayName("AC-6: Read timeout triggers retry and succeeds on second gateway call")
        void ac6ReadTimeoutTriggersRetryAndRecovers() throws Exception {
            STUB.reset();
            clock.set(T0);
            String invId = seedInvoice(port);

            STUB.enqueue("POST /v1/charges",
                    StubReply.delayed(201, "{\"chargeId\":\"ch_slow\",\"status\":\"SUCCEEDED\",\"declineCode\":null}", 1000L),
                    StubReply.of(201, "{\"chargeId\":\"ch_fast\",\"status\":\"SUCCEEDED\",\"declineCode\":null}")
            );
            long tStart = System.nanoTime();
            Reply recovered = post(port, "/api/invoices/" + invId + "/payments", "{\"idempotencyKey\":\"pay-to\"}");
            long elapsedMs = Duration.ofNanos(System.nanoTime() - tStart).toMillis();
            assertEquals(201, recovered.status());
            assertEquals(2, recovered.json().get("attempts").asInt());
            assertTrue(elapsedMs >= 250 && elapsedMs < 1500);
        }

        @Test
        @Tag("risk-time")
        @DisplayName("AC-33: Overridden 1-minute signature-tolerance rejects 61s-old timestamp")
        void ac33OverriddenSignatureTolerance() throws Exception {
            clock.set(T0);
            byte[] whBody = "{\"eventId\":\"e1\",\"type\":\"charge.succeeded\",\"chargeId\":\"c\",\"merchantReference\":\"m\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}"
                    .getBytes(StandardCharsets.UTF_8);
            String staleSig = PaymentTestFixture.signWebhook(SECRET, T0_EPOCH - 61L, whBody);
            Reply staleResp = postWebhook(port, staleSig, whBody);
            assertEquals(401, staleResp.status());
            assertEquals("STALE_SIGNATURE", staleResp.json().get("error").asString());
        }

        @Test
        @DisplayName("AC-22: Scheduled reconcile waits initialDelay before first background poll")
        void ac22NoImmediateBackgroundPollWhenIntervalIsPT1H() throws Exception {
            STUB.reset();
            clock.set(T0.plus(Duration.ofMinutes(10)));
            Thread.sleep(250);
            assertEquals(0, STUB.requestsFor("GET", "/v1/charges").size());
        }
    }

    @Nested
    @SpringBootTest(
            webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {
                    "billing.gateway.max-attempts=1",
                    "billing.payments.reconcile-interval=PT1H",
                    "billing.outbox.publish-interval=PT1H"
            }
    )
    class SingleAttemptOverrideContext {

        @DynamicPropertySource
        static void registerProps(DynamicPropertyRegistry registry) {
            String db = "single_att_" + UUID.randomUUID().toString().replace("-", "");
            registry.add("spring.datasource.url", () ->
                    "jdbc:h2:mem:" + db + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
            registry.add("billing.gateway.base-url", STUB::baseUrl);
        }

        @Value("${local.server.port}")
        int port;

        @Test
        @DisplayName("AC-33: max-attempts=1 override makes exactly one gateway call on 503")
        void ac33SingleAttemptOverride() throws Exception {
            STUB.reset();
            STUB.setDefault("POST /v1/charges", StubReply.of(503, "{}"));
            String invId = seedInvoice(port);
            Reply r = post(port, "/api/invoices/" + invId + "/payments", "{\"idempotencyKey\":\"pay-1\"}");
            assertEquals(202, r.status());
            assertEquals(1, r.json().get("attempts").asInt());
            assertEquals(1, STUB.requestsFor("POST", "/v1/charges").size());
        }
    }

    @Nested
    @SpringBootTest(
            webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {
                    "billing.gateway.connect-timeout=PT0.2S",
                    "billing.gateway.initial-backoff=PT0.01S",
                    "billing.payments.reconcile-interval=PT1H",
                    "billing.outbox.publish-interval=PT1H"
            }
    )
    class ClosedPortGatewayContext {

        @DynamicPropertySource
        static void registerProps(DynamicPropertyRegistry registry) {
            String db = "closed_port_" + UUID.randomUUID().toString().replace("-", "");
            registry.add("spring.datasource.url", () ->
                    "jdbc:h2:mem:" + db + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
            registry.add("billing.gateway.base-url", () -> "http://127.0.0.1:" + CLOSED_PORT);
        }

        @Value("${local.server.port}")
        int port;

        @Test
        @Tag("risk-infra-errors")
        @DisplayName("AC-7: Closed gateway port makes 3 connection attempts and returns 202 PENDING")
        void ac7ClosedGatewayPortReturns202PendingWith3Attempts() throws Exception {
            String invId = seedInvoice(port);
            Reply r = post(port, "/api/invoices/" + invId + "/payments", "{\"idempotencyKey\":\"pay-dead\"}");
            assertEquals(202, r.status());
            assertEquals("PENDING", r.json().get("status").asString());
            assertTrue(r.json().get("chargeId").isNull());
            assertEquals(3, r.json().get("attempts").asInt());
        }
    }

    @Nested
    @Import(ClockConfig.class)
    @SpringBootTest(
            webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
            properties = {
                    "billing.gateway.initial-backoff=PT0.01S",
                    "billing.payments.reconcile-interval=PT1H",
                    "billing.outbox.publish-interval=PT1H"
            }
    )
    class TransactionalRollbackContext {

        @DynamicPropertySource
        static void registerProps(DynamicPropertyRegistry registry) {
            String db = "rollback_ctx_" + UUID.randomUUID().toString().replace("-", "");
            registry.add("spring.datasource.url", () ->
                    "jdbc:h2:mem:" + db + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1");
            registry.add("billing.gateway.base-url", STUB::baseUrl);
        }

        @Value("${local.server.port}")
        int port;

        @Autowired
        MutableClock clock;

        @Autowired
        JdbcClient jdbc;

        @MockitoSpyBean
        AuditEventRepository auditEventRepository;

        @BeforeEach
        void cleanUp() {
            reset(auditEventRepository);
            STUB.reset();
            clock.set(T0);
            jdbc.sql("DELETE FROM refunds").update();
            jdbc.sql("DELETE FROM payments").update();
            jdbc.sql("DELETE FROM outbox_events").update();
            jdbc.sql("DELETE FROM payment_gateway_events").update();
        }

        @Test
        @Tag("risk-atomicity")
        @DisplayName("AC-36: Failure on final audit write rolls back payment, invoice, outbox, webhook dedup, and refund")
        void ac36AtomicityRollbackAcrossAllSettlementPaths() throws Exception {
            String inv1 = seedInvoice(port);
            String inv2 = seedInvoice(port);

            doThrow(new RuntimeException("simulated audit failure"))
                    .when(auditEventRepository)
                    .append(argThat(ev -> ev != null && "INVOICE_PAID".equals(ev.eventType())));

            assertEquals(500, postRawStatus(port, "/api/invoices/" + inv1 + "/payments", "{\"idempotencyKey\":\"pay-1\"}"));
            String pay1 = get(port, "/api/invoices/" + inv1 + "/payments").json().get(0).get("id").asString();
            assertEquals("PENDING", get(port, "/api/payments/" + pay1).json().get("status").asString());
            assertEquals("OPEN", get(port, "/api/invoices/" + inv1).json().get("status").asString());
            assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM outbox_events").query(Long.class).single());
            assertEquals(0, get(port, "/api/audit-events?entityType=PAYMENT&entityId=" + pay1).json().size());

            byte[] whBody = ("{\"eventId\":\"evt_rb_1\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_wh\","
                    + "\"merchantReference\":\"" + pay1 + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                    .getBytes(StandardCharsets.UTF_8);
            String sig = PaymentTestFixture.signWebhook(SECRET, T0_EPOCH, whBody);
            assertEquals(500, postWebhookRawStatus(port, sig, whBody));
            assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM payment_gateway_events").query(Long.class).single());
            assertEquals("PENDING", get(port, "/api/payments/" + pay1).json().get("status").asString());

            assertEquals(500, postRawStatus(port, "/api/invoices/" + inv2 + "/payments", "{\"idempotencyKey\":\"pay-2\"}"));
            String pay2 = get(port, "/api/invoices/" + inv2 + "/payments").json().get(0).get("id").asString();
            clock.set(T0.plus(Duration.ofMinutes(20)));
            assertEquals(500, postRawStatus(port, "/api/payments/reconcile", ""));
            assertEquals("PENDING", get(port, "/api/payments/" + pay2).json().get("status").asString());

            reset(auditEventRepository);
            long t20Epoch = T0.plus(Duration.ofMinutes(20)).getEpochSecond();
            Reply whRetry = postWebhook(port, PaymentTestFixture.signWebhook(SECRET, t20Epoch, whBody), whBody);
            assertEquals(200, whRetry.status());
            assertEquals("APPLIED", whRetry.json().get("outcome").asString());
            assertEquals("SUCCEEDED", get(port, "/api/payments/" + pay1).json().get("status").asString());

            Reply recOk = post(port, "/api/payments/reconcile", "");
            assertEquals(200, recOk.status());
            assertEquals(1, recOk.json().get("succeeded").asInt());
            assertEquals("SUCCEEDED", get(port, "/api/payments/" + pay2).json().get("status").asString());

            clock.set(T0);
            doThrow(new RuntimeException("simulated refund audit failure"))
                    .when(auditEventRepository)
                    .append(argThat(ev -> ev != null && "PAYMENT_REFUNDED".equals(ev.eventType())));
            assertEquals(500, postRawStatus(port, "/api/payments/" + pay1 + "/refunds",
                    "{\"idempotencyKey\":\"ref-rb\",\"amount\":\"30.00\"}"));
            assertEquals("PENDING", get(port, "/api/payments/" + pay1 + "/refunds").json().get(0).get("status").asString());
            assertEquals("0.00", get(port, "/api/payments/" + pay1).json().get("refundedAmount").asString());

            reset(auditEventRepository);
            clock.set(T0.plus(Duration.ofMinutes(20)));
            Reply refRec = post(port, "/api/payments/reconcile", "");
            assertEquals(1, refRec.json().get("succeeded").asInt());
            assertEquals("30.00", get(port, "/api/payments/" + pay1).json().get("refundedAmount").asString());
        }
    }

    private static String seedInvoice(int port) throws Exception {
        String sfx = UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        String plan = "PR_" + sfx;
        post(port, "/api/plans", "{\"code\":\"" + plan + "\",\"name\":\"P\",\"tier\":\"GROWTH\","
                + "\"cycle\":\"MONTHLY\",\"basePrice\":\"60.25\",\"includedUnits\":100,\"overageUnitPrice\":\"0.10\"}");
        String accId = post(port, "/api/accounts", "{\"externalRef\":\"org-" + sfx + "\",\"name\":\"O\"}")
                .json().get("id").asString();
        return post(port, "/api/subscriptions",
                "{\"accountId\":\"" + accId + "\",\"planCode\":\"" + plan + "\",\"seats\":2,\"startDate\":\"2027-03-01\"}")
                .json().get("initialInvoice").get("id").asString();
    }

    private static Reply get(int port, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        return new Reply(resp.statusCode(), JSON.readTree(resp.body()));
    }

    private static Reply post(int port, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        return new Reply(resp.statusCode(), JSON.readTree(resp.body()));
    }

    private static int postRawStatus(int port, String path, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return HTTP.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private static Reply postWebhook(int port, String signatureHeader, byte[] rawBody) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/payment-gateway/webhooks"))
                .header("Gateway-Signature", signatureHeader)
                .POST(HttpRequest.BodyPublishers.ofByteArray(rawBody))
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        return new Reply(resp.statusCode(), JSON.readTree(resp.body()));
    }

    private static int postWebhookRawStatus(int port, String signatureHeader, byte[] rawBody) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/payment-gateway/webhooks"))
                .header("Gateway-Signature", signatureHeader)
                .POST(HttpRequest.BodyPublishers.ofByteArray(rawBody))
                .build();
        return HTTP.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private record Reply(int status, JsonNode json) {
    }
}
