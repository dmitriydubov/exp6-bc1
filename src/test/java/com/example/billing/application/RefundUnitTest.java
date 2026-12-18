package com.example.billing.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.application.PaymentGatewayPort.RefundGatewayOutcome;
import com.example.billing.application.PaymentTestFixture.SeededInvoice;
import com.example.billing.domain.AuditEvent;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.Money;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RefundUnitTest {

    @Test
    @Tag("risk-money")
    @DisplayName("AC-23: Partial and full refunds update payment balance, status, outbox, and audit")
    void ac23PartialAndFullRefundLifecycle() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();
        Payment paid = fx.paymentService.pay(seeded.invoice().id(), "pay-1").payment();

        RefundWriteResult r1 = fx.refundService.refund(paid.id(), "ref-1", "30.00");
        assertFalse(r1.replayed());
        Refund ref1 = r1.refund();
        assertEquals(Money.parse("30.00"), ref1.amount());
        assertEquals(RefundStatus.SUCCEEDED, ref1.status());
        assertEquals("re_1", ref1.gatewayRefundId());
        assertNull(ref1.failureReason());
        assertEquals(1, fx.refundCalls.size());
        assertEquals("ch_1", fx.refundCalls.get(0).chargeId());
        assertEquals(ref1.id(), fx.refundCalls.get(0).merchantReference());
        assertEquals(Money.parse("30.00"), fx.refundCalls.get(0).amount());

        Payment afterFirst = fx.paymentService.getById(paid.id());
        assertEquals(Money.parse("30.00"), afterFirst.refundedAmount());
        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, afterFirst.status());
        assertEquals(InvoiceStatus.PAID, fx.base.invoiceService.getById(seeded.invoice().id()).status());

        List<OutboxEvent> outbox = fx.allOutboxEvents();
        assertEquals(2, outbox.size());
        OutboxEvent refundOutbox = outbox.get(1);
        assertEquals("PAYMENT", refundOutbox.aggregateType());
        assertEquals(paid.id(), refundOutbox.aggregateId());
        assertEquals("PAYMENT_REFUNDED", refundOutbox.eventType());
        assertTrue(refundOutbox.payload().contains("\"refundId\":\"" + ref1.id() + "\""));
        assertTrue(refundOutbox.payload().contains("\"refundedTotal\":\"30.00\""));

        List<AuditEvent> payAudits = fx.base.auditService.listByEntity("PAYMENT", paid.id());
        assertEquals("PAYMENT_REFUNDED", payAudits.get(payAudits.size() - 1).eventType());
        assertEquals("refundId=" + ref1.id() + ",amount=30.00,refundedTotal=30.00",
                payAudits.get(payAudits.size() - 1).payload());

        fx.enqueueRefunds(RefundGatewayOutcome.succeeded("re_2"));
        Refund ref2 = fx.refundService.refund(paid.id(), "ref-2", "90.50").refund();
        assertEquals(RefundStatus.SUCCEEDED, ref2.status());
        Payment afterSecond = fx.paymentService.getById(paid.id());
        assertEquals(Money.parse("120.50"), afterSecond.refundedAmount());
        assertEquals(PaymentStatus.REFUNDED, afterSecond.status());

        BillingException overFull = assertThrows(BillingException.class,
                () -> fx.refundService.refund(paid.id(), "ref-3", "0.01"));
        assertEquals("PAYMENT_NOT_REFUNDABLE", overFull.code());
        assertEquals("REFUNDED", overFull.detail());
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 409, 422})
    @Tag("risk-infra-errors")
    @DisplayName("AC-24: Refund gateway rejections, failures, retries, and exhaustion")
    void ac24RefundGatewayOutcomesAndRetries(int rejectionCode) {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();
        Payment paid = fx.paymentService.pay(seeded.invoice().id(), "pay-1").payment();

        fx.enqueueRefunds(RefundGatewayOutcome.failed("re_2", "FAILED"));
        Refund failed = fx.refundService.refund(paid.id(), "ref-failed", "30.00").refund();
        assertEquals(RefundStatus.FAILED, failed.status());
        assertEquals("FAILED", failed.failureReason());
        assertEquals("re_2", failed.gatewayRefundId());
        assertEquals(Money.ZERO, fx.paymentService.getById(paid.id()).refundedAmount());
        assertEquals(1, fx.allOutboxEvents().size());

        fx.enqueueRefunds(RefundGatewayOutcome.failed(null, "GATEWAY_REJECTED:" + rejectionCode));
        Refund rejected = fx.refundService.refund(paid.id(), "ref-rej", "30.00").refund();
        assertEquals(2, fx.refundCalls.size());
        assertEquals(RefundStatus.FAILED, rejected.status());
        assertEquals("GATEWAY_REJECTED:" + rejectionCode, rejected.failureReason());

        fx.enqueueRefunds(RefundGatewayOutcome.transientError(), RefundGatewayOutcome.succeeded("re_retry"));
        Refund retried = fx.refundService.refund(paid.id(), "ref-retry", "30.00").refund();
        assertEquals(4, fx.refundCalls.size());
        assertEquals(fx.refundCalls.get(2).merchantReference(), fx.refundCalls.get(3).merchantReference());
        assertEquals(RefundStatus.SUCCEEDED, retried.status());

        fx.enqueueRefunds(
                RefundGatewayOutcome.transientError(),
                RefundGatewayOutcome.transientError(),
                RefundGatewayOutcome.transientError()
        );
        Refund exhausted = fx.refundService.refund(paid.id(), "ref-exhaust", "30.00").refund();
        assertEquals(7, fx.refundCalls.size());
        assertEquals(RefundStatus.PENDING, exhausted.status());
        assertEquals(Money.parse("30.00"), fx.paymentService.getById(paid.id()).refundedAmount());
    }

    @Test
    @Tag("risk-replay")
    @DisplayName("AC-25: Refund idempotency replay and amount conflict detection")
    void ac25RefundIdempotencyAndConflict() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();
        Payment paid = fx.paymentService.pay(seeded.invoice().id(), "pay-1").payment();

        Refund first = fx.refundService.refund(paid.id(), "ref-1", "30.00").refund();
        RefundWriteResult replayExact = fx.refundService.refund(paid.id(), "ref-1", "30.00");
        assertTrue(replayExact.replayed());
        assertEquals(first.id(), replayExact.refund().id());

        RefundWriteResult replayShortScale = fx.refundService.refund(paid.id(), " ref-1 ", "30");
        assertTrue(replayShortScale.replayed());
        assertEquals(1, fx.refundCalls.size());

        BillingException conflict = assertThrows(BillingException.class,
                () -> fx.refundService.refund(paid.id(), "ref-1", "31.00"));
        assertEquals(BillingException.Kind.CONFLICT, conflict.kind());
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.code());
        assertEquals("ref-1", conflict.detail());

        fx.enqueueRefunds(RefundGatewayOutcome.succeeded("re_rest"));
        fx.refundService.refund(paid.id(), "ref-2", "90.50");
        assertEquals(PaymentStatus.REFUNDED, fx.paymentService.getById(paid.id()).status());

        RefundWriteResult replayAfterRefunded = fx.refundService.refund(paid.id(), "ref-1", "30.00");
        assertTrue(replayAfterRefunded.replayed());
    }

    @Test
    @Tag("risk-storage")
    @Tag("risk-input-cost")
    @Tag("risk-money")
    @Tag("risk-state")
    @DisplayName("AC-26: Refund input validation bounds, cost protection, and remaining balance check")
    void ac26RefundValidationAndRemainingBalanceOrder() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();
        Payment paid = fx.paymentService.pay(seeded.invoice().id(), "pay-1").payment();

        assertRefundErr(() -> fx.refundService.refund("bad id", null, null),
                BillingException.Kind.INVALID, "VALIDATION", "paymentId");
        assertRefundErr(() -> fx.refundService.refund(paid.id(), "bad key", null),
                BillingException.Kind.INVALID, "VALIDATION", "idempotencyKey");
        assertRefundErr(() -> fx.refundService.refund(paid.id(), "ref-v", null),
                BillingException.Kind.INVALID, "VALIDATION", "amount");
        assertRefundErr(() -> fx.refundService.refund(paid.id(), "ref-v", "0.00"),
                BillingException.Kind.INVALID, "VALIDATION", "amount");
        assertRefundErr(() -> fx.refundService.refund(paid.id(), "ref-v", "-1.00"),
                BillingException.Kind.INVALID, "VALIDATION", "amount");
        assertRefundErr(() -> fx.refundService.refund(paid.id(), "ref-v", "30.001"),
                BillingException.Kind.INVALID, "VALIDATION", "amount");
        assertRefundErr(() -> fx.refundService.refund(paid.id(), "ref-v", "abc"),
                BillingException.Kind.INVALID, "VALIDATION", "amount");
        assertRefundErr(() -> fx.refundService.refund(paid.id(), "ref-v", "1000000000000.00"),
                BillingException.Kind.INVALID, "VALIDATION", "amount");

        long startNanos = System.nanoTime();
        assertRefundErr(() -> fx.refundService.refund(paid.id(), "ref-v", "1E+20000000"),
                BillingException.Kind.INVALID, "VALIDATION", "amount");
        assertRefundErr(() -> fx.refundService.refund(paid.id(), "ref-v", "1E-20000000"),
                BillingException.Kind.INVALID, "VALIDATION", "amount");
        assertTrue(Duration.ofNanos(System.nanoTime() - startNanos).compareTo(Duration.ofSeconds(1)) < 0);
        assertEquals(Money.parse("0.01"), RefundAmountValidator.requireRefundAmount("0.01", "amount"));
        assertEquals(Money.parse("999999999999.99"),
                RefundAmountValidator.requireRefundAmount("999999999999.99", "amount"));

        assertRefundErr(() -> fx.refundService.refund("missing-pay", "ref-1", "0.01"),
                BillingException.Kind.NOT_FOUND, "NOT_FOUND", "missing-pay");

        fx.refundService.refund(paid.id(), "ref-1", "30.00");
        fx.enqueueRefunds(
                RefundGatewayOutcome.transientError(),
                RefundGatewayOutcome.transientError(),
                RefundGatewayOutcome.transientError()
        );
        Refund pendingRef = fx.refundService.refund(paid.id(), "ref-2", "50.00").refund();
        assertEquals(RefundStatus.PENDING, pendingRef.status());

        assertRefundErr(() -> fx.refundService.refund(paid.id(), "ref-too-much", "40.51"),
                BillingException.Kind.UNPROCESSABLE, "REFUND_EXCEEDS_PAYMENT", "40.50");

        fx.enqueueRefunds(RefundGatewayOutcome.succeeded("re_exact"));
        Refund exactFit = fx.refundService.refund(paid.id(), "ref-exact", "40.50").refund();
        assertEquals(RefundStatus.SUCCEEDED, exactFit.status());

        Payment pendingPay = new Payment("p-pend", seeded.invoice().id(), seeded.account().id(), "k-p",
                Money.parse("10.00"), Money.ZERO, PaymentStatus.PENDING, null, null, 0,
                PaymentTestFixture.T0, PaymentTestFixture.T0);
        Payment failedPay = new Payment("p-fail", seeded.invoice().id(), seeded.account().id(), "k-f",
                Money.parse("10.00"), Money.ZERO, PaymentStatus.FAILED, null, "DECLINED:", 1,
                PaymentTestFixture.T0, PaymentTestFixture.T0);
        fx.base.payments.putDirect(pendingPay);
        fx.base.payments.putDirect(failedPay);
        assertRefundErr(() -> fx.refundService.refund("p-pend", "r1", "1.00"),
                BillingException.Kind.UNPROCESSABLE, "PAYMENT_NOT_REFUNDABLE", "PENDING");
        assertRefundErr(() -> fx.refundService.refund("p-fail", "r1", "1.00"),
                BillingException.Kind.UNPROCESSABLE, "PAYMENT_NOT_REFUNDABLE", "FAILED");
    }

    private static void assertRefundErr(
            Runnable call, BillingException.Kind kind, String code, String detail
    ) {
        BillingException ex = assertThrows(BillingException.class, call::run);
        assertEquals(kind, ex.kind());
        assertEquals(code, ex.code());
        assertEquals(detail, ex.detail());
    }
}
