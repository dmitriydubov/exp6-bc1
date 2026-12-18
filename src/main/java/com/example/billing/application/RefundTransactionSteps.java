package com.example.billing.application;

import com.example.billing.application.PaymentGatewayPort.RefundGatewayOutcome;
import com.example.billing.domain.Money;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.transaction.annotation.Transactional;

/**
 * Short transactional persistence steps for partial refunds and balance updates.
 */
public class RefundTransactionSteps {

    public record RefundBeginResult(Refund refund, String chargeId, boolean replayed) {
    }

    private static final String AGGREGATE_PAYMENT = "PAYMENT";

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final OutboxEventRepository outbox;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;

    public RefundTransactionSteps(
            PaymentRepository payments,
            RefundRepository refunds,
            OutboxEventRepository outbox,
            AuditService audit,
            IdGenerator ids,
            Clock clock
    ) {
        this.payments = payments;
        this.refunds = refunds;
        this.outbox = outbox;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
    }

    @Transactional
    public RefundBeginResult beginRefund(String paymentId, String idempotencyKey, Money amount) {
        Payment payment = payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> BillingException.notFound(paymentId));
        Optional<Refund> existing = refunds.findByPaymentAndIdempotencyKey(paymentId, idempotencyKey);
        if (existing.isPresent()) {
            return verifyReplay(existing.get(), amount, payment.chargeId());
        }
        if (payment.status() != PaymentStatus.SUCCEEDED && payment.status() != PaymentStatus.PARTIALLY_REFUNDED) {
            throw BillingException.unprocessable("PAYMENT_NOT_REFUNDABLE", payment.status().name());
        }
        Money pendingSum = refunds.sumPendingByPayment(paymentId);
        Money remaining = payment.amount().subtract(payment.refundedAmount()).subtract(pendingSum);
        if (amount.compareTo(remaining) > 0) {
            throw BillingException.unprocessable("REFUND_EXCEEDS_PAYMENT", remaining.toString());
        }
        Instant now = clock.instant();
        Refund candidate = new Refund(
                ids.nextId(), paymentId, idempotencyKey, amount, RefundStatus.PENDING, null, null, now, now
        );
        if (!refunds.insertIfAbsent(candidate)) {
            Refund raced = refunds.findByPaymentAndIdempotencyKey(paymentId, idempotencyKey)
                    .orElseThrow(() -> BillingException.conflict("IDEMPOTENCY_CONFLICT", idempotencyKey));
            return verifyReplay(raced, amount, payment.chargeId());
        }
        return new RefundBeginResult(candidate, payment.chargeId(), false);
    }

    @Transactional
    public Refund completeRefundCall(String paymentId, String refundId, RefundGatewayOutcome outcome) {
        Payment payment = payments.findByIdForUpdate(paymentId)
                .orElseThrow(() -> BillingException.notFound(paymentId));
        Instant now = clock.instant();
        switch (outcome.kind()) {
            case SUCCEEDED -> applySucceeded(payment, refundId, outcome.gatewayRefundId(), now);
            case FAILED -> refunds.completeFailedFromPending(
                    refundId, outcome.gatewayRefundId(), outcome.failureReason(), now);
            case TRANSIENT_ERROR -> {
            }
        }
        return refunds.findById(refundId).orElseThrow();
    }

    @Transactional
    public boolean reconcileSucceeded(String paymentId, String refundId, String gatewayRefundId) {
        Payment payment = payments.findByIdForUpdate(paymentId).orElseThrow();
        return applySucceeded(payment, refundId, gatewayRefundId, clock.instant());
    }

    @Transactional
    public boolean reconcileFailed(String paymentId, String refundId, String gatewayRefundId, String reason) {
        payments.findByIdForUpdate(paymentId).orElseThrow();
        return refunds.completeFailedFromPending(refundId, gatewayRefundId, reason, clock.instant());
    }

    private boolean applySucceeded(Payment payment, String refundId, String gatewayRefundId, Instant now) {
        if (!refunds.completeSucceededFromPending(refundId, gatewayRefundId, now)) {
            return false;
        }
        Refund settled = refunds.findById(refundId).orElseThrow();
        Money refundedTotal = payment.refundedAmount().add(settled.amount());
        PaymentStatus nextStatus = refundedTotal.compareTo(payment.amount()) >= 0
                ? PaymentStatus.REFUNDED : PaymentStatus.PARTIALLY_REFUNDED;
        payments.updateRefunded(payment.id(), refundedTotal, nextStatus, now);
        String payload = OutboxPayloads.paymentRefunded(payment.id(), settled.id(), settled.amount(), refundedTotal);
        outbox.insert(OutboxEvent.unpublished(ids.nextId(), AGGREGATE_PAYMENT, payment.id(), "PAYMENT_REFUNDED", payload, now));
        audit.append(AGGREGATE_PAYMENT, payment.id(), "PAYMENT_REFUNDED",
                "refundId=" + settled.id() + ",amount=" + settled.amount() + ",refundedTotal=" + refundedTotal);
        return true;
    }

    private static RefundBeginResult verifyReplay(Refund existing, Money amount, String chargeId) {
        if (!existing.amount().equals(amount)) {
            throw BillingException.conflict("IDEMPOTENCY_CONFLICT", existing.idempotencyKey());
        }
        return new RefundBeginResult(existing, chargeId, true);
    }
}
