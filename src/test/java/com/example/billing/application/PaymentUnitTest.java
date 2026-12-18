package com.example.billing.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.web.PaymentViewMapper;
import com.example.billing.application.PaymentGatewayPort.ChargeGatewayOutcome;
import com.example.billing.application.PaymentTestFixture.SeededInvoice;
import com.example.billing.domain.AuditEvent;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.Money;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

class PaymentUnitTest {

    @Test
    @DisplayName("AC-1: Successful payment settles invoice and writes outbox and audit")
    void ac1SuccessfulPaymentSettlesInvoiceAndWritesOutboxAndAudit() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();

        PaymentWriteResult res = fx.paymentService.pay(seeded.invoice().id(), "pay-1");
        assertFalse(res.replayed());
        Payment p = res.payment();
        assertEquals(seeded.invoice().id(), p.invoiceId());
        assertEquals(seeded.account().id(), p.accountId());
        assertEquals(Money.parse("120.50"), p.amount());
        assertEquals(Money.ZERO, p.refundedAmount());
        assertEquals(PaymentStatus.SUCCEEDED, p.status());
        assertEquals("ch_1", p.chargeId());
        assertNull(p.failureReason());
        assertEquals(1, p.attempts());
        assertEquals(PaymentTestFixture.T0, p.createdAt());
        assertEquals(PaymentTestFixture.T0, p.updatedAt());

        assertEquals(1, fx.chargeCalls.size());
        PaymentGatewayPort.ChargeGatewayRequest req = fx.chargeCalls.get(0);
        assertEquals(p.id(), req.merchantReference());
        assertEquals(Money.parse("120.50"), req.amount());
        assertEquals("USD", req.currency());
        assertEquals("Invoice " + seeded.invoice().id(), req.description());

        Invoice settled = fx.base.invoiceService.getById(seeded.invoice().id());
        assertEquals(InvoiceStatus.PAID, settled.status());
        assertEquals(PaymentTestFixture.T0, settled.paidAt());

        List<OutboxEvent> outbox = fx.allOutboxEvents();
        assertEquals(1, outbox.size());
        OutboxEvent ev = outbox.get(0);
        assertEquals("INVOICE", ev.aggregateType());
        assertEquals(seeded.invoice().id(), ev.aggregateId());
        assertEquals("INVOICE_PAID", ev.eventType());
        assertEquals(PaymentTestFixture.T0, ev.createdAt());
        assertNull(ev.publishedAt());
        assertTrue(ev.payload().contains("\"paymentId\":\"" + p.id() + "\""));
        assertTrue(ev.payload().contains("\"amount\":\"120.50\""));

        List<AuditEvent> payAudit = fx.base.auditService.listByEntity("PAYMENT", p.id());
        assertEquals(1, payAudit.size());
        assertEquals("PAYMENT_SUCCEEDED", payAudit.get(0).eventType());
        assertEquals("invoiceId=" + seeded.invoice().id() + ",amount=120.50,chargeId=ch_1", payAudit.get(0).payload());

        List<AuditEvent> invAudit = fx.base.auditService.listByEntity("INVOICE", seeded.invoice().id());
        assertEquals("INVOICE_PAID", invAudit.get(invAudit.size() - 1).eventType());
    }

    @Test
    @Tag("risk-state")
    @DisplayName("AC-4: Declined payment records reason, keeps invoice OPEN, and allows new key")
    void ac4DeclinedPaymentKeepsInvoiceOpenAndAllowsRetryWithNewKey() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();
        fx.enqueueCharges(
                ChargeGatewayOutcome.failed("ch_3", "DECLINED:insufficient_funds"),
                ChargeGatewayOutcome.failed("ch_4", "DECLINED:"),
                ChargeGatewayOutcome.succeeded("ch_5")
        );

        Payment first = fx.paymentService.pay(seeded.invoice().id(), "pay-1").payment();
        assertEquals(PaymentStatus.FAILED, first.status());
        assertEquals("DECLINED:insufficient_funds", first.failureReason());
        assertEquals("ch_3", first.chargeId());
        assertEquals(1, first.attempts());
        assertEquals(InvoiceStatus.OPEN, fx.base.invoiceService.getById(seeded.invoice().id()).status());

        Payment second = fx.paymentService.pay(seeded.invoice().id(), "pay-null-code").payment();
        assertEquals("DECLINED:", second.failureReason());

        Payment third = fx.paymentService.pay(seeded.invoice().id(), "pay-2").payment();
        assertEquals(PaymentStatus.SUCCEEDED, third.status());
        assertEquals(InvoiceStatus.PAID, fx.base.invoiceService.getById(seeded.invoice().id()).status());
        assertEquals("PAYMENT_FAILED", fx.allOutboxEvents().get(0).eventType());
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 409, 422})
    @Tag("risk-infra-errors")
    @DisplayName("AC-5: Gateway rejection 400/409/422 fails without retry")
    void ac5GatewayRejectionFailsWithoutRetry(int code) {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();
        fx.enqueueCharges(ChargeGatewayOutcome.failed(null, "GATEWAY_REJECTED:" + code));

        Payment p = fx.paymentService.pay(seeded.invoice().id(), "pay-1").payment();
        assertEquals(1, fx.chargeCalls.size());
        assertTrue(fx.recordedSleeps.isEmpty());
        assertEquals(PaymentStatus.FAILED, p.status());
        assertEquals("GATEWAY_REJECTED:" + code, p.failureReason());
        assertEquals(1, p.attempts());
        assertEquals(InvoiceStatus.OPEN, fx.base.invoiceService.getById(seeded.invoice().id()).status());
        assertEquals(1, fx.allOutboxEvents().size());
        assertTrue(fx.allOutboxEvents().get(0).payload().contains("\"reason\":\"GATEWAY_REJECTED:" + code + "\""));
    }

    @Test
    @Tag("risk-infra-errors")
    @DisplayName("AC-7: Exhausted transient errors and interrupted backoff leave payment PENDING")
    void ac7ExhaustedRetriesLeavePaymentPending() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();
        fx.setDefaultCharge(ChargeGatewayOutcome.transientError());

        Payment p = fx.paymentService.pay(seeded.invoice().id(), "pay-1").payment();
        assertEquals(3, fx.chargeCalls.size());
        assertEquals(PaymentStatus.PENDING, p.status());
        assertNull(p.chargeId());
        assertNull(p.failureReason());
        assertEquals(3, p.attempts());
        assertTrue(fx.allOutboxEvents().isEmpty());
        assertEquals(InvoiceStatus.OPEN, fx.base.invoiceService.getById(seeded.invoice().id()).status());

        PaymentTestFixture fxSingle = new PaymentTestFixture();
        SeededInvoice seeded2 = fxSingle.seedStandardInvoice();
        fxSingle.setDefaultCharge(ChargeGatewayOutcome.transientError());
        PaymentService singleAttemptSvc = fxSingle.buildPaymentService(
                new GatewayClientSettings(1, Duration.ofMillis(200), "USD"));
        Payment single = singleAttemptSvc.pay(seeded2.invoice().id(), "pay-1").payment();
        assertEquals(1, fxSingle.chargeCalls.size());
        assertEquals(1, single.attempts());
        assertEquals(PaymentStatus.PENDING, single.status());

        PaymentTestFixture fxInterrupt = new PaymentTestFixture();
        SeededInvoice seeded3 = fxInterrupt.seedStandardInvoice();
        fxInterrupt.setDefaultCharge(ChargeGatewayOutcome.transientError());
        fxInterrupt.setInterruptOnSleep(true);
        try {
            Payment interrupted = fxInterrupt.paymentService.pay(seeded3.invoice().id(), "pay-1").payment();
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(1, interrupted.attempts());
            assertEquals(PaymentStatus.PENDING, interrupted.status());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @Tag("risk-time")
    @DisplayName("AC-8: Exponential backoff records exact durations without advancing clock")
    void ac8ExponentialBackoffDurations() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();
        fx.setDefaultCharge(ChargeGatewayOutcome.transientError());
        fx.paymentService.pay(seeded.invoice().id(), "pay-1");
        assertEquals(List.of(Duration.ofMillis(200), Duration.ofMillis(400)), fx.recordedSleeps);
        assertEquals(PaymentTestFixture.T0, fx.base.clock.instant());

        PaymentTestFixture fx5 = new PaymentTestFixture();
        SeededInvoice seeded5 = fx5.seedStandardInvoice();
        fx5.setDefaultCharge(ChargeGatewayOutcome.transientError());
        PaymentService svc5 = fx5.buildPaymentService(
                new GatewayClientSettings(5, Duration.ofMillis(100), "USD"));
        svc5.pay(seeded5.invoice().id(), "pay-1");
        assertEquals(
                List.of(Duration.ofMillis(100), Duration.ofMillis(200), Duration.ofMillis(400), Duration.ofMillis(800)),
                fx5.recordedSleeps
        );
    }

    @Test
    @Tag("risk-replay")
    @DisplayName("AC-10: Idempotent payment replay returns stored state without side effects")
    void ac10IdempotentPaymentReplay() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();
        fx.enqueueCharges(
                ChargeGatewayOutcome.failed("ch_f", "DECLINED:lost_card"),
                ChargeGatewayOutcome.succeeded("ch_ok")
        );

        Payment failed = fx.paymentService.pay(seeded.invoice().id(), "pay-1").payment();
        PaymentWriteResult failedReplay = fx.paymentService.pay(seeded.invoice().id(), " pay-1 ");
        assertTrue(failedReplay.replayed());
        assertEquals(failed.id(), failedReplay.payment().id());
        assertEquals(PaymentStatus.FAILED, failedReplay.payment().status());
        assertEquals(1, fx.chargeCalls.size());
        assertEquals(1, fx.allOutboxEvents().size());

        Payment succeeded = fx.paymentService.pay(seeded.invoice().id(), "pay-2").payment();
        PaymentWriteResult okReplay = fx.paymentService.pay(seeded.invoice().id(), "  pay-2  ");
        assertTrue(okReplay.replayed());
        assertEquals(succeeded.id(), okReplay.payment().id());
        assertEquals(2, fx.chargeCalls.size());
        assertEquals(2, fx.allOutboxEvents().size());

        Payment winner = new Payment("race-win", seeded.invoice().id(), seeded.account().id(), "pay-race",
                seeded.invoice().total(), Money.ZERO, PaymentStatus.SUCCEEDED, "ch_r", null, 1,
                PaymentTestFixture.T0, PaymentTestFixture.T0);
        PaymentTestFixture fxRace = new PaymentTestFixture();
        SeededInvoice s2 = fxRace.seedStandardInvoice();
        Payment winner2 = new Payment("race-win", s2.invoice().id(), s2.account().id(), "pay-race",
                s2.invoice().total(), Money.ZERO, PaymentStatus.PENDING, null, null, 0,
                PaymentTestFixture.T0, PaymentTestFixture.T0);
        fxRace.base.payments.simulateInsertRace(winner2);
        PaymentWriteResult raced = fxRace.paymentService.pay(s2.invoice().id(), "pay-race");
        assertTrue(raced.replayed());
        assertEquals("race-win", raced.payment().id());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-state")
    @DisplayName("AC-11: Payment validation and state guard ordering")
    void ac11PaymentValidationAndGuardOrder() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();
        String invId = seeded.invoice().id();

        assertBillingError(() -> fx.paymentService.pay("bad id", null), BillingException.Kind.INVALID, "VALIDATION", "invoiceId");
        assertBillingError(() -> fx.paymentService.pay(invId, null), BillingException.Kind.INVALID, "VALIDATION", "idempotencyKey");
        assertBillingError(() -> fx.paymentService.pay(invId, ""), BillingException.Kind.INVALID, "VALIDATION", "idempotencyKey");
        assertBillingError(() -> fx.paymentService.pay(invId, "   "), BillingException.Kind.INVALID, "VALIDATION", "idempotencyKey");
        assertBillingError(() -> fx.paymentService.pay(invId, "k".repeat(65)), BillingException.Kind.INVALID, "VALIDATION", "idempotencyKey");
        assertBillingError(() -> fx.paymentService.pay(invId, "bad key"), BillingException.Kind.INVALID, "VALIDATION", "idempotencyKey");
        assertBillingError(() -> fx.paymentService.pay("missing-inv", "bad key"), BillingException.Kind.INVALID, "VALIDATION", "idempotencyKey");
        assertBillingError(() -> fx.paymentService.pay("missing-inv", "pay-1"), BillingException.Kind.NOT_FOUND, "NOT_FOUND", "missing-inv");

        fx.enqueueCharges(ChargeGatewayOutcome.pending("ch_p"));
        Payment pending = fx.paymentService.pay(invId, "k".repeat(64)).payment();
        assertEquals(PaymentStatus.PENDING, pending.status());
        assertBillingError(() -> fx.paymentService.pay(invId, "pay-other"),
                BillingException.Kind.CONFLICT, "PAYMENT_IN_PROGRESS", pending.id());

        PaymentTestFixture fxPaid = new PaymentTestFixture();
        SeededInvoice sPaid = fxPaid.seedStandardInvoice();
        fxPaid.base.invoiceService.pay(sPaid.invoice().id());
        assertBillingError(() -> fxPaid.paymentService.pay(sPaid.invoice().id(), "pay-1"),
                BillingException.Kind.UNPROCESSABLE, "INVOICE_NOT_OPEN", "PAID");

        PaymentTestFixture fxVoid = new PaymentTestFixture();
        SeededInvoice sVoid = fxVoid.seedStandardInvoice();
        fxVoid.base.invoiceService.voidInvoice(sVoid.invoice().id());
        assertBillingError(() -> fxVoid.paymentService.pay(sVoid.invoice().id(), "pay-1"),
                BillingException.Kind.UNPROCESSABLE, "INVOICE_NOT_OPEN", "VOID");
    }

    @Test
    @Tag("risk-state")
    @Tag("risk-contract")
    @DisplayName("AC-13: Manual pay and void blocked when PENDING payment exists")
    void ac13ManualPayAndVoidRespectPendingPayment() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();
        fx.enqueueCharges(ChargeGatewayOutcome.pending("ch_p"));
        Payment pending = fx.paymentService.pay(seeded.invoice().id(), "pay-1").payment();

        assertBillingError(() -> fx.base.invoiceService.pay(seeded.invoice().id()),
                BillingException.Kind.CONFLICT, "PAYMENT_IN_PROGRESS", pending.id());
        assertBillingError(() -> fx.base.invoiceService.voidInvoice(seeded.invoice().id()),
                BillingException.Kind.CONFLICT, "PAYMENT_IN_PROGRESS", pending.id());

        PaymentTestFixture fxFailedOnly = new PaymentTestFixture();
        SeededInvoice s2 = fxFailedOnly.seedStandardInvoice();
        fxFailedOnly.enqueueCharges(ChargeGatewayOutcome.failed("ch_f", "DECLINED:x"));
        fxFailedOnly.paymentService.pay(s2.invoice().id(), "pay-f");
        assertEquals(1, fxFailedOnly.allOutboxEvents().size());

        Invoice paidManually = fxFailedOnly.base.invoiceService.pay(s2.invoice().id());
        assertEquals(InvoiceStatus.PAID, paidManually.status());
        assertEquals(1, fxFailedOnly.allOutboxEvents().size());
        assertBillingError(() -> fxFailedOnly.base.invoiceService.pay(s2.invoice().id()),
                BillingException.Kind.UNPROCESSABLE, "INVOICE_NOT_OPEN", "PAID");
    }

    @Test
    @Tag("risk-race")
    @Tag("risk-state")
    @DisplayName("AC-37: Conditional PENDING transitions do not overwrite already-final records")
    void ac37ConditionalTransitionFromPendingIsIdempotentOnRace() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();
        Payment alreadySucceeded = new Payment("p-closed", seeded.invoice().id(), seeded.account().id(), "pay-1",
                seeded.invoice().total(), Money.ZERO, PaymentStatus.SUCCEEDED, "ch_webhook", null, 0,
                PaymentTestFixture.T0, PaymentTestFixture.T0);
        fx.base.payments.putDirect(alreadySucceeded);
        fx.base.payments.setForceConditionalTransitionClosed(true);

        Payment result = fx.paymentSteps.completeChargeCall(
                seeded.invoice().id(), "p-closed", ChargeGatewayOutcome.succeeded("ch_late"), 1);
        assertEquals(PaymentStatus.SUCCEEDED, result.status());
        assertEquals("ch_webhook", result.chargeId());
        assertEquals(HttpStatus.CREATED, PaymentViewMapper.resolvePaymentStatus(new PaymentWriteResult(result, false)));
        assertTrue(fx.allOutboxEvents().isEmpty());
        assertEquals(InvoiceStatus.OPEN, fx.base.invoiceService.getById(seeded.invoice().id()).status());

        Refund closedRefund = new Refund("r-closed", "p-closed", "ref-1", Money.parse("10.00"),
                RefundStatus.SUCCEEDED, "re_early", null, PaymentTestFixture.T0, PaymentTestFixture.T0);
        fx.putRefundDirect(closedRefund);
        fx.setForceRefundTransitionClosed(true);
        Refund refResult = fx.refundSteps.completeRefundCall(
                "p-closed", "r-closed", PaymentGatewayPort.RefundGatewayOutcome.succeeded("re_late"));
        assertEquals(RefundStatus.SUCCEEDED, refResult.status());
        assertEquals("re_early", refResult.gatewayRefundId());
        assertEquals(HttpStatus.CREATED, PaymentViewMapper.resolveRefundStatus(new RefundWriteResult(refResult, false)));
        assertEquals(Money.ZERO, fx.base.payments.findById("p-closed").orElseThrow().refundedAmount());
        assertTrue(fx.allOutboxEvents().isEmpty());
    }

    @Test
    @Tag("risk-time")
    @DisplayName("AC-39: All timestamps derive exclusively from Clock")
    void ac39AllTimestampsDeriveFromClock() {
        PaymentTestFixture fx = new PaymentTestFixture();
        Instant t1 = Instant.parse("2028-01-15T09:30:00Z");
        fx.base.setNow(t1);
        SeededInvoice seeded = fx.seedStandardInvoice();
        fx.enqueueCharges(ChargeGatewayOutcome.pending("ch_p"));
        Payment created = fx.paymentService.pay(seeded.invoice().id(), "pay-clock").payment();
        assertEquals(t1, created.createdAt());
        assertEquals(t1, created.updatedAt());

        Instant t2 = t1.plus(Duration.ofMinutes(20));
        fx.base.setNow(t2);
        fx.putChargeStatus(created.id(),
                new PaymentGatewayPort.ChargeStatusOutcome(
                        PaymentGatewayPort.ChargeStatusOutcome.Kind.SUCCEEDED, "ch_rec", null));
        fx.reconciliationService.reconcile();
        Payment settled = fx.paymentService.getById(created.id());
        assertEquals(t2, settled.updatedAt());
        assertEquals(t2, fx.base.invoiceService.getById(seeded.invoice().id()).paidAt());
        assertEquals(t2, fx.allOutboxEvents().get(0).createdAt());

        Instant t3 = t2.plusSeconds(5);
        fx.base.setNow(t3);
        fx.outboxPublishService.publishNextBatch();
        assertEquals(t3, fx.allOutboxEvents().get(0).publishedAt());
    }

    @Test
    @DisplayName("AC-40: Domain and application packages respect layer boundaries and avoid system clock")
    void ac40LayerArchitectureAndNoDirectSystemClock() throws IOException {
        Path mainJava = Path.of("src/main/java/com/example/billing");
        try (Stream<Path> files = Files.walk(mainJava)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String src = Files.readString(file);
                assertFalse(src.contains("Instant.now("), "Instant.now forbidden in " + file);
                assertFalse(src.contains("System.currentTimeMillis("), "System.currentTimeMillis forbidden in " + file);
                if (file.startsWith(mainJava.resolve("domain"))) {
                    assertFalse(src.contains("org.springframework"), "Spring forbidden in domain: " + file);
                    assertFalse(src.contains("tools.jackson"), "Jackson forbidden in domain: " + file);
                    assertFalse(src.contains("java.sql"), "JDBC forbidden in domain: " + file);
                }
                if (file.startsWith(mainJava.resolve("application"))) {
                    assertFalse(src.contains("tools.jackson"), "Jackson forbidden in application: " + file);
                    assertFalse(src.contains("RestClient"), "RestClient forbidden in application: " + file);
                    assertFalse(src.contains("JdbcClient"), "JdbcClient forbidden in application: " + file);
                }
            }
        }
    }

    private static void assertBillingError(
            Runnable action, BillingException.Kind kind, String code, String detail
    ) {
        BillingException ex = assertThrows(BillingException.class, action::run);
        assertEquals(kind, ex.kind());
        assertEquals(code, ex.code());
        assertEquals(detail, ex.detail());
    }
}
