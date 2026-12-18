package com.example.billing.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.outbox.LogOutboxEventPublisher;
import com.example.billing.application.PaymentGatewayPort.ChargeGatewayOutcome;
import com.example.billing.application.PaymentGatewayPort.ChargeStatusOutcome;
import com.example.billing.application.PaymentGatewayPort.RefundGatewayOutcome;
import com.example.billing.application.PaymentGatewayPort.RefundStatusOutcome;
import com.example.billing.application.PaymentTestFixture.SeededInvoice;
import com.example.billing.config.BillingGatewayProperties;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.Money;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import com.example.billing.domain.WebhookOutcome;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class WebhookAndReconcileUnitTest {

    private static final long T0_EPOCH = 1804680000L;

    @Test
    @Tag("risk-input-cost")
    @Tag("risk-time")
    @DisplayName("AC-14: Webhook signature header format, tolerance boundaries, and HMAC checks")
    void ac14WebhookSignatureHeaderAndFreshnessChecks() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();
        fx.enqueueCharges(ChargeGatewayOutcome.pending("ch_p"));
        Payment pending = fx.paymentService.pay(seeded.invoice().id(), "pay-1").payment();
        byte[] body = webhookJson("evt_1", "charge.succeeded", "ch_1", pending.id(), "2027-03-10T11:59:00Z", null);
        String validHex = "a".repeat(64);

        assertAuthErr(() -> fx.webhookService.process(null, "{bad".getBytes(StandardCharsets.UTF_8)),
                "INVALID_SIGNATURE", "Gateway-Signature");
        assertAuthErr(() -> fx.webhookService.process("garbage", body), "INVALID_SIGNATURE", "Gateway-Signature");
        assertAuthErr(() -> fx.webhookService.process("t=abc,v1=" + validHex, body), "INVALID_SIGNATURE", "Gateway-Signature");
        assertAuthErr(() -> fx.webhookService.process("v1=" + validHex + ",t=" + T0_EPOCH, body), "INVALID_SIGNATURE", "Gateway-Signature");
        assertAuthErr(() -> fx.webhookService.process("t=" + T0_EPOCH, body), "INVALID_SIGNATURE", "Gateway-Signature");
        assertAuthErr(() -> fx.webhookService.process("t=" + T0_EPOCH + ",v1=", body), "INVALID_SIGNATURE", "Gateway-Signature");
        assertAuthErr(() -> fx.webhookService.process("t=" + T0_EPOCH + ", v1=" + validHex, body), "INVALID_SIGNATURE", "Gateway-Signature");

        long start = System.nanoTime();
        assertAuthErr(() -> fx.webhookService.process("x".repeat(4000), body), "INVALID_SIGNATURE", "Gateway-Signature");
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(1)) < 0);

        assertAuthErr(() -> fx.webhookService.process("t=1804679699,v1=bad", body), "STALE_SIGNATURE", "t");
        assertAuthErr(() -> fx.webhookService.process(
                PaymentTestFixture.signWebhook(PaymentTestFixture.DEFAULT_SECRET, 1804679699L, body), body),
                "STALE_SIGNATURE", "t");
        assertAuthErr(() -> fx.webhookService.process(
                PaymentTestFixture.signWebhook(PaymentTestFixture.DEFAULT_SECRET, 1804680301L, body), body),
                "STALE_SIGNATURE", "t");
        assertAuthErr(() -> fx.webhookService.process("t=999999999999999999,v1=" + validHex, body),
                "STALE_SIGNATURE", "t");

        assertAuthErr(() -> fx.webhookService.process(
                PaymentTestFixture.signWebhook("wrong-secret", T0_EPOCH, body), body), "INVALID_SIGNATURE", "v1");
        String validSig = PaymentTestFixture.signWebhook(PaymentTestFixture.DEFAULT_SECRET, T0_EPOCH, body);
        byte[] tampered = body.clone();
        tampered[tampered.length - 2] = 'X';
        assertAuthErr(() -> fx.webhookService.process(validSig, tampered), "INVALID_SIGNATURE", "v1");
        String upperSig = "t=" + T0_EPOCH + ",v1=" + validSig.substring(validSig.indexOf("v1=") + 3).toUpperCase();
        assertAuthErr(() -> fx.webhookService.process(upperSig, body), "INVALID_SIGNATURE", "v1");
        assertEquals(0, fx.gatewayEventCount());

        WebhookAck lowerBound = fx.webhookService.process(
                PaymentTestFixture.signWebhook(PaymentTestFixture.DEFAULT_SECRET, 1804679700L, body), body);
        assertEquals(WebhookOutcome.APPLIED, lowerBound.outcome());

        byte[] body2 = webhookJson("evt_2", "charge.succeeded", "ch_1", pending.id(), "2027-03-10T11:59:00Z", null);
        WebhookAck upperBound = fx.webhookService.process(
                PaymentTestFixture.signWebhook(PaymentTestFixture.DEFAULT_SECRET, 1804680300L, body2), body2);
        assertEquals(WebhookOutcome.ALREADY_FINAL, upperBound.outcome());
    }

    @Test
    @DisplayName("AC-15: Exact HMAC-SHA256 test vector and raw-byte preservation")
    void ac15TestVectorAndRawByteSignature() {
        PaymentTestFixture fx = new PaymentTestFixture();
        byte[] vectorBody = ("{\"eventId\":\"evt_1\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_1\","
                + "\"merchantReference\":\"pay-1\",\"occurredAt\":\"2027-03-10T11:59:00Z\",\"declineCode\":null}")
                .getBytes(StandardCharsets.UTF_8);
        assertEquals(146, vectorBody.length);
        String expectedV1 = "d453ef16060432e0a868a51533d1470ffe5ead7d75d6c9288fefd477a508e01e";
        assertEquals("t=1804680000,v1=" + expectedV1,
                PaymentTestFixture.signWebhook("local-dev-secret", 1804680000L, vectorBody));

        WebhookAck vectorAck = fx.webhookService.process("t=1804680000,v1=" + expectedV1, vectorBody);
        assertEquals(WebhookOutcome.UNKNOWN_PAYMENT, vectorAck.outcome());

        String flipped = "t=1804680000,v1=e" + expectedV1.substring(1);
        assertAuthErr(() -> fx.webhookService.process(flipped, vectorBody), "INVALID_SIGNATURE", "v1");

        SeededInvoice seeded = fx.seedStandardInvoice();
        fx.enqueueCharges(ChargeGatewayOutcome.pending("ch_p"));
        Payment pending = fx.paymentService.pay(seeded.invoice().id(), "pay-raw").payment();
        byte[] prettyBody = ("{\n  \"occurredAt\" : \"2027-03-10T11:59:00Z\",\n  \"merchantReference\" : \""
                + pending.id() + "\",\n  \"chargeId\" : \"ch_pretty\",\n  \"type\" : \"charge.succeeded\",\n"
                + "  \"eventId\" : \"evt_pretty\"\n}").getBytes(StandardCharsets.UTF_8);
        byte[] compactBody = webhookJson(
                "evt_pretty", "charge.succeeded", "ch_pretty", pending.id(), "2027-03-10T11:59:00Z", null);

        String compactSig = PaymentTestFixture.signWebhook(PaymentTestFixture.DEFAULT_SECRET, T0_EPOCH, compactBody);
        assertAuthErr(() -> fx.webhookService.process(compactSig, prettyBody), "INVALID_SIGNATURE", "v1");

        String prettySig = PaymentTestFixture.signWebhook(PaymentTestFixture.DEFAULT_SECRET, T0_EPOCH, prettyBody);
        assertEquals(WebhookOutcome.APPLIED, fx.webhookService.process(prettySig, prettyBody).outcome());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-input-cost")
    @DisplayName("AC-16: Webhook JSON payload validation order and field bounds")
    void ac16WebhookPayloadValidationOrderAndBounds() {
        PaymentTestFixture fx = new PaymentTestFixture();
        assertSignedInvalid(fx, "not json", "body");
        assertSignedInvalid(fx, "[]", "body");
        assertSignedInvalid(fx, "", "body");
        assertSignedInvalid(fx, "{}", "eventId");
        assertSignedInvalid(fx, "{\"eventId\":\"\"}", "eventId");
        assertSignedInvalid(fx, "{\"eventId\":\"" + "e".repeat(201) + "\",\"type\":\"charge.succeeded\","
                + "\"chargeId\":\"c\",\"merchantReference\":\"m\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}", "eventId");
        assertSignedInvalid(fx, "{\"eventId\":\"e1\"}", "type");
        assertSignedInvalid(fx, "{\"eventId\":\"e1\",\"type\":\"charge.refunded\",\"chargeId\":\"c\","
                + "\"merchantReference\":\"m\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}", "type");
        assertSignedInvalid(fx, "{\"eventId\":\"e1\",\"type\":\"charge.succeeded\"}", "chargeId");
        assertSignedInvalid(fx, "{\"eventId\":\"e1\",\"type\":\"charge.succeeded\",\"chargeId\":\"c\"}", "merchantReference");
        assertSignedInvalid(fx, "{\"eventId\":\"e1\",\"type\":\"charge.succeeded\",\"chargeId\":\"c\","
                + "\"merchantReference\":\"m\"}", "occurredAt");
        assertSignedInvalid(fx, "{\"eventId\":\"e1\",\"type\":\"charge.succeeded\",\"chargeId\":\"c\","
                + "\"merchantReference\":\"m\",\"occurredAt\":\"2027-03-10\"}", "occurredAt");
        assertSignedInvalid(fx, "{\"eventId\":\"e1\",\"type\":\"charge.succeeded\",\"chargeId\":\"c\","
                + "\"merchantReference\":\"m\",\"occurredAt\":\"" + "2".repeat(10_000) + "\"}", "occurredAt");
        assertEquals(0, fx.gatewayEventCount());
    }

    @Test
    @DisplayName("AC-17: Webhook charge.succeeded and charge.declined transition PENDING payment")
    void ac17WebhookTransitionsPendingPayment() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice s1 = fx.seedStandardInvoice();
        fx.enqueueCharges(ChargeGatewayOutcome.pending("ch_init"));
        Payment p1 = fx.paymentService.pay(s1.invoice().id(), "pay-1").payment();

        WebhookAck ack1 = sendSigned(fx, webhookJson(
                "evt_1", "charge.succeeded", "ch_9", p1.id(), "2027-03-10T11:59:00Z", null));
        assertEquals(WebhookOutcome.APPLIED, ack1.outcome());
        Payment settled1 = fx.paymentService.getById(p1.id());
        assertEquals(PaymentStatus.SUCCEEDED, settled1.status());
        assertEquals("ch_9", settled1.chargeId());
        assertEquals(Instant.parse("2027-03-10T11:59:00Z"),
                fx.base.invoiceService.getById(s1.invoice().id()).paidAt());
        assertTrue(fx.allOutboxEvents().get(0).payload().contains("\"paidAt\":\"2027-03-10T11:59:00Z\""));

        PaymentTestFixture fxDec = new PaymentTestFixture();
        SeededInvoice s2 = fxDec.seedStandardInvoice();
        fxDec.enqueueCharges(ChargeGatewayOutcome.pending("ch_p2"));
        Payment p2 = fxDec.paymentService.pay(s2.invoice().id(), "pay-2").payment();
        WebhookAck decAck = sendSigned(fxDec, webhookJson(
                "evt_dec", "charge.declined", "ch_d", p2.id(), "2027-03-10T11:59:00Z", "card_declined"));
        assertEquals(WebhookOutcome.APPLIED, decAck.outcome());
        assertEquals(PaymentStatus.FAILED, fxDec.paymentService.getById(p2.id()).status());
        assertEquals("DECLINED:card_declined", fxDec.paymentService.getById(p2.id()).failureReason());
        assertEquals(InvoiceStatus.OPEN, fxDec.base.invoiceService.getById(s2.invoice().id()).status());
    }

    @Test
    @Tag("risk-replay")
    @Tag("risk-state")
    @DisplayName("AC-18: Webhook deduplicates duplicate, unknown, and already-final deliveries")
    void ac18WebhookDeduplicationOutcomes() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice s1 = fx.seedStandardInvoice();
        fx.enqueueCharges(ChargeGatewayOutcome.pending("ch_init"));
        Payment p1 = fx.paymentService.pay(s1.invoice().id(), "pay-1").payment();

        assertEquals(WebhookOutcome.APPLIED, sendSigned(fx, webhookJson(
                "evt_1", "charge.succeeded", "ch_9", p1.id(), "2027-03-10T11:59:00Z", null)).outcome());
        assertEquals(WebhookOutcome.DUPLICATE, sendSigned(fx, webhookJson(
                "evt_1", "charge.succeeded", "ch_9", p1.id(), "2027-03-10T11:59:00Z", null)).outcome());
        assertEquals(WebhookOutcome.UNKNOWN_PAYMENT, sendSigned(fx, webhookJson(
                "evt_2", "charge.succeeded", "ch_x", "unknown-1", "2027-03-10T11:59:00Z", null)).outcome());
        assertEquals(WebhookOutcome.DUPLICATE, sendSigned(fx, webhookJson(
                "evt_2", "charge.succeeded", "ch_x", "unknown-1", "2027-03-10T11:59:00Z", null)).outcome());
        assertEquals(WebhookOutcome.ALREADY_FINAL, sendSigned(fx, webhookJson(
                "evt_3", "charge.succeeded", "ch_9", p1.id(), "2027-03-10T11:59:00Z", null)).outcome());
        assertEquals(WebhookOutcome.DUPLICATE, sendSigned(fx, webhookJson(
                "evt_3", "charge.succeeded", "ch_9", p1.id(), "2027-03-10T11:59:00Z", null)).outcome());
    }

    @Test
    @Tag("risk-time")
    @DisplayName("AC-20: Stuck payment reconciliation respects cutoff and gateway statuses")
    void ac20ReconcilePayments() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice s1 = fx.seedStandardInvoice();
        fx.enqueueCharges(
                ChargeGatewayOutcome.transientError(),
                ChargeGatewayOutcome.transientError(),
                ChargeGatewayOutcome.transientError()
        );
        Payment p1 = fx.paymentService.pay(s1.invoice().id(), "pay-1").payment();

        fx.base.setNow(Instant.parse("2027-03-10T12:14:59Z"));
        ReconciliationResult early = fx.reconciliationService.reconcile();
        assertEquals(new ReconciliationResult(0, 0, 0, 0), early);
        assertTrue(fx.chargeStatusCalls.isEmpty());

        fx.base.setNow(Instant.parse("2027-03-10T12:15:00Z"));
        fx.putChargeStatus(p1.id(), new ChargeStatusOutcome(ChargeStatusOutcome.Kind.PENDING, "ch_7", null));
        assertEquals(new ReconciliationResult(1, 0, 0, 1), fx.reconciliationService.reconcile());

        fx.putChargeStatus(p1.id(), new ChargeStatusOutcome(ChargeStatusOutcome.Kind.TRANSIENT_ERROR, null, null));
        assertEquals(new ReconciliationResult(1, 0, 0, 1), fx.reconciliationService.reconcile());

        fx.putChargeStatus(p1.id(), new ChargeStatusOutcome(ChargeStatusOutcome.Kind.SUCCEEDED, "ch_7", null));
        assertEquals(new ReconciliationResult(1, 1, 0, 0), fx.reconciliationService.reconcile());
        assertEquals(PaymentStatus.SUCCEEDED, fx.paymentService.getById(p1.id()).status());
        assertEquals(Instant.parse("2027-03-10T12:15:00Z"),
                fx.base.invoiceService.getById(s1.invoice().id()).paidAt());
        assertEquals(new ReconciliationResult(0, 0, 0, 0), fx.reconciliationService.reconcile());
    }

    @Test
    @Tag("risk-time")
    @DisplayName("AC-21: Stuck refund reconciliation updates payment balance and aggregates counters")
    void ac21ReconcileRefundsAndCombinedCounters() {
        PaymentTestFixture fx2 = new PaymentTestFixture();
        SeededInvoice sA = fx2.seedStandardInvoice();
        Payment paidA = fx2.paymentService.pay(sA.invoice().id(), "pay-a").payment();
        fx2.enqueueRefunds(
                RefundGatewayOutcome.transientError(),
                RefundGatewayOutcome.transientError(),
                RefundGatewayOutcome.transientError()
        );
        Refund pendingRef = fx2.refundService.refund(paidA.id(), "ref-1", "30.00").refund();

        String accB = fx2.base.accountService.create(new CreateAccountCommand("org-b", "Org B")).id();
        String invB = fx2.base.subscriptionService.create(
                new CreateSubscriptionCommand(accB, "PAY_M", 1, "2027-03-01")).initialInvoice().id();
        fx2.enqueueCharges(
                ChargeGatewayOutcome.transientError(),
                ChargeGatewayOutcome.transientError(),
                ChargeGatewayOutcome.transientError()
        );
        Payment pendingPayB = fx2.paymentService.pay(invB, "pay-b").payment();

        fx2.base.setNow(Instant.parse("2027-03-10T12:15:00Z"));
        fx2.putChargeStatus(pendingPayB.id(), new ChargeStatusOutcome(ChargeStatusOutcome.Kind.NOT_FOUND, null, null));
        fx2.putRefundStatus(pendingRef.id(), new RefundStatusOutcome(RefundStatusOutcome.Kind.SUCCEEDED, "re_7", null));
        ReconciliationResult combined = fx2.reconciliationService.reconcile();
        assertEquals(new ReconciliationResult(2, 1, 1, 0), combined);
        assertEquals("NOT_CHARGED", fx2.paymentService.getById(pendingPayB.id()).failureReason());
        assertEquals(RefundStatus.SUCCEEDED, fx2.refundService.listByPayment(paidA.id()).get(0).status());
        assertEquals(Money.parse("30.00"), fx2.paymentService.getById(paidA.id()).refundedAmount());

        fx2.base.setNow(PaymentTestFixture.T0);
        fx2.enqueueRefunds(
                RefundGatewayOutcome.transientError(),
                RefundGatewayOutcome.transientError(),
                RefundGatewayOutcome.transientError()
        );
        Refund r404 = fx2.refundService.refund(paidA.id(), "ref-404", "10.00").refund();
        fx2.enqueueRefunds(
                RefundGatewayOutcome.transientError(),
                RefundGatewayOutcome.transientError(),
                RefundGatewayOutcome.transientError()
        );
        Refund rFail = fx2.refundService.refund(paidA.id(), "ref-fail", "10.00").refund();
        fx2.base.setNow(Instant.parse("2027-03-10T12:15:00Z"));
        fx2.putRefundStatus(r404.id(), new RefundStatusOutcome(RefundStatusOutcome.Kind.NOT_FOUND, null, null));
        fx2.putRefundStatus(rFail.id(), new RefundStatusOutcome(RefundStatusOutcome.Kind.FAILED, "re_f", "FAILED"));
        assertEquals(new ReconciliationResult(2, 0, 2, 0), fx2.reconciliationService.reconcile());
        assertEquals("NOT_REFUNDED", fx2.refunds.findById(r404.id()).orElseThrow().failureReason());
        assertEquals("FAILED", fx2.refunds.findById(rFail.id()).orElseThrow().failureReason());
    }

    @Test
    @Tag("risk-order")
    @Tag("risk-volume")
    @DisplayName("AC-30: Outbox publisher respects seq ordering, stops on failure, and caps batch at 100")
    void ac30OutboxPublishOrderingFailureAndVolumeCap(CapturedOutput output) {
        PaymentTestFixture fx = new PaymentTestFixture();
        fx.outbox.insert(OutboxEvent.unpublished("ob-1", "INVOICE", "inv-1", "INVOICE_PAID", "{\"a\":\"1\"}", PaymentTestFixture.T0));
        fx.outbox.insert(OutboxEvent.unpublished("ob-2", "PAYMENT", "pay-2", "PAYMENT_FAILED", "{\"a\":\"2\"}", PaymentTestFixture.T0));
        fx.outbox.insert(OutboxEvent.unpublished("ob-3", "PAYMENT", "pay-3", "PAYMENT_REFUNDED", "{\"a\":\"3\"}", PaymentTestFixture.T0));

        fx.setFailPublishOnCall(2);
        int firstRun = fx.outboxPublishService.publishNextBatch();
        assertEquals(1, firstRun);
        List<OutboxEvent> afterFail = fx.allOutboxEvents();
        assertEquals(PaymentTestFixture.T0, afterFail.get(0).publishedAt());
        assertNull(afterFail.get(1).publishedAt());
        assertNull(afterFail.get(2).publishedAt());

        fx.setFailPublishOnCall(-1);
        int secondRun = fx.outboxPublishService.publishNextBatch();
        assertEquals(2, secondRun);
        assertEquals(List.of("ob-1", "ob-2", "ob-3"), fx.publishedEvents.stream().map(OutboxEvent::id).toList());
        assertEquals(0, fx.outboxPublishService.publishNextBatch());

        LogOutboxEventPublisher logPublisher = new LogOutboxEventPublisher();
        logPublisher.publish(afterFail.get(0));
        assertTrue(output.getAll().contains("ob-1"));
        assertTrue(output.getAll().contains("INVOICE_PAID"));

        PaymentTestFixture fxVol = new PaymentTestFixture();
        for (int i = 1; i <= 105; i++) {
            fxVol.outbox.insert(OutboxEvent.unpublished(
                    "vol-" + i, "PAYMENT", "p-" + i, "PAYMENT_FAILED", "{}", PaymentTestFixture.T0));
        }
        assertEquals(100, fxVol.outboxPublishService.publishNextBatch());
        assertEquals(5, fxVol.outboxPublishService.publishNextBatch());
    }

    @Test
    @DisplayName("AC-41: Webhook secret and signature header never leak to logs or exception messages")
    void ac41SecretAndSignatureNeverLeak(CapturedOutput output) {
        String topSecret = "top-secret-key-xyz-98765";
        String rawHeader = "t=1804680000,v1=deadbeef99887766554433221100ffeeddccbbaa";
        PaymentTestFixture fx = new PaymentTestFixture();
        WebhookSettings settings = new WebhookSettings(topSecret, Duration.ofMinutes(5));
        WebhookService svc = fx.buildWebhookService(settings);

        BillingException ex = assertThrows(BillingException.class,
                () -> svc.process(rawHeader, "{}".getBytes(StandardCharsets.UTF_8)));
        assertFalse(ex.getMessage().contains(topSecret));
        assertFalse(ex.getMessage().contains("deadbeef99887766554433221100ffeeddccbbaa"));
        assertFalse(ex.detail().contains(topSecret));
        assertFalse(ex.detail().contains(rawHeader));
        assertFalse(settings.toString().contains(topSecret));

        BillingGatewayProperties props = new BillingGatewayProperties(
                "http://localhost:8099", Duration.ofSeconds(1), Duration.ofSeconds(2),
                3, Duration.ofMillis(200), "USD", topSecret, Duration.ofMinutes(5));
        assertFalse(props.toString().contains(topSecret));
        assertFalse(output.getAll().contains(topSecret));
        assertFalse(output.getAll().contains("deadbeef99887766554433221100ffeeddccbbaa"));
    }

    private static WebhookAck sendSigned(PaymentTestFixture fx, byte[] body) {
        String sig = PaymentTestFixture.signWebhook(PaymentTestFixture.DEFAULT_SECRET, T0_EPOCH, body);
        return fx.webhookService.process(sig, body);
    }

    private static void assertSignedInvalid(PaymentTestFixture fx, String rawJson, String expectedField) {
        byte[] body = rawJson.getBytes(StandardCharsets.UTF_8);
        String sig = PaymentTestFixture.signWebhook(PaymentTestFixture.DEFAULT_SECRET, T0_EPOCH, body);
        BillingException ex = assertThrows(BillingException.class, () -> fx.webhookService.process(sig, body));
        assertEquals(BillingException.Kind.INVALID, ex.kind());
        assertEquals("VALIDATION", ex.code());
        assertEquals(expectedField, ex.detail());
    }

    private static void assertAuthErr(Runnable call, String expectedCode, String expectedDetail) {
        BillingException ex = assertThrows(BillingException.class, call::run);
        assertEquals(BillingException.Kind.UNAUTHORIZED, ex.kind());
        assertEquals(expectedCode, ex.code());
        assertEquals(expectedDetail, ex.detail());
    }

    private static byte[] webhookJson(
            String eventId, String type, String chargeId, String merchantRef, String occurredAt, String declineCode
    ) {
        String dc = declineCode == null ? "null" : "\"" + declineCode + "\"";
        String json = "{\"eventId\":\"" + eventId + "\",\"type\":\"" + type + "\",\"chargeId\":\"" + chargeId
                + "\",\"merchantReference\":\"" + merchantRef + "\",\"occurredAt\":\"" + occurredAt
                + "\",\"declineCode\":" + dc + "}";
        return json.getBytes(StandardCharsets.UTF_8);
    }
}
