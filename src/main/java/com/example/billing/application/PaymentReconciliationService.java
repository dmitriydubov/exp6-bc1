package com.example.billing.application;

import com.example.billing.application.PaymentGatewayPort.ChargeStatusOutcome;
import com.example.billing.application.PaymentGatewayPort.RefundStatusOutcome;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

/**
 * Reconciles stuck pending payments and refunds by polling gateway status outside DB transactions.
 */
public class PaymentReconciliationService {

    private static final int BATCH_LIMIT = 100;

    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final PaymentGatewayPort gateway;
    private final PaymentTransactionSteps paymentSteps;
    private final RefundTransactionSteps refundSteps;
    private final ReconciliationSettings settings;
    private final Clock clock;

    public PaymentReconciliationService(
            PaymentRepository payments,
            RefundRepository refunds,
            PaymentGatewayPort gateway,
            PaymentTransactionSteps paymentSteps,
            RefundTransactionSteps refundSteps,
            ReconciliationSettings settings,
            Clock clock
    ) {
        this.payments = payments;
        this.refunds = refunds;
        this.gateway = gateway;
        this.paymentSteps = paymentSteps;
        this.refundSteps = refundSteps;
        this.settings = settings;
        this.clock = clock;
    }

    public ReconciliationResult reconcile() {
        Instant cutoff = clock.instant().minus(settings.stuckAfter());
        List<Payment> stuckPayments = payments.findStuckPending(cutoff, BATCH_LIMIT);
        List<Refund> stuckRefunds = refunds.findStuckPending(cutoff, BATCH_LIMIT);

        int checked = 0;
        int succeeded = 0;
        int failed = 0;
        int stillPending = 0;

        for (Payment payment : stuckPayments) {
            checked++;
            ChargeStatusOutcome outcome = gateway.getChargeStatus(payment.id());
            switch (outcome.kind()) {
                case SUCCEEDED -> {
                    if (paymentSteps.reconcileSucceeded(payment.invoiceId(), payment.id(), outcome.chargeId())) {
                        succeeded++;
                    }
                }
                case FAILED -> {
                    if (paymentSteps.reconcileFailed(
                            payment.invoiceId(), payment.id(), outcome.chargeId(), outcome.failureReason())) {
                        failed++;
                    }
                }
                case NOT_FOUND -> {
                    if (paymentSteps.reconcileFailed(
                            payment.invoiceId(), payment.id(), null, "NOT_CHARGED")) {
                        failed++;
                    }
                }
                case PENDING, TRANSIENT_ERROR -> {
                    if (isPaymentStillPending(payment.id())) {
                        stillPending++;
                    }
                }
            }
        }

        for (Refund refund : stuckRefunds) {
            checked++;
            RefundStatusOutcome outcome = gateway.getRefundStatus(refund.id());
            switch (outcome.kind()) {
                case SUCCEEDED -> {
                    if (refundSteps.reconcileSucceeded(refund.paymentId(), refund.id(), outcome.gatewayRefundId())) {
                        succeeded++;
                    }
                }
                case FAILED -> {
                    if (refundSteps.reconcileFailed(
                            refund.paymentId(), refund.id(), outcome.gatewayRefundId(), outcome.failureReason())) {
                        failed++;
                    }
                }
                case NOT_FOUND -> {
                    if (refundSteps.reconcileFailed(
                            refund.paymentId(), refund.id(), null, "NOT_REFUNDED")) {
                        failed++;
                    }
                }
                case TRANSIENT_ERROR -> {
                    if (isRefundStillPending(refund.id())) {
                        stillPending++;
                    }
                }
            }
        }

        return new ReconciliationResult(checked, succeeded, failed, stillPending);
    }

    private boolean isPaymentStillPending(String paymentId) {
        return payments.findById(paymentId)
                .map(p -> p.status() == PaymentStatus.PENDING)
                .orElse(false);
    }

    private boolean isRefundStillPending(String refundId) {
        return refunds.findById(refundId)
                .map(r -> r.status() == RefundStatus.PENDING)
                .orElse(false);
    }
}
