package com.example.billing.application;

import com.example.billing.application.PaymentGatewayPort.RefundGatewayOutcome;
import com.example.billing.application.PaymentGatewayPort.RefundGatewayRequest;
import com.example.billing.application.RefundTransactionSteps.RefundBeginResult;
import com.example.billing.domain.Money;
import com.example.billing.domain.Refund;
import java.time.Duration;
import java.util.List;

/**
 * Orchestrates idempotent partial refunds outside database transactions with bounded retries.
 */
public class RefundService {

    private final RefundTransactionSteps steps;
    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final PaymentGatewayPort gateway;
    private final BackoffSleeper sleeper;
    private final GatewayClientSettings settings;

    public RefundService(
            RefundTransactionSteps steps,
            PaymentRepository payments,
            RefundRepository refunds,
            PaymentGatewayPort gateway,
            BackoffSleeper sleeper,
            GatewayClientSettings settings
    ) {
        this.steps = steps;
        this.payments = payments;
        this.refunds = refunds;
        this.gateway = gateway;
        this.sleeper = sleeper;
        this.settings = settings;
    }

    public RefundWriteResult refund(String rawPaymentId, String rawIdempotencyKey, String rawAmount) {
        String paymentId = InputValidator.requireKey(rawPaymentId, "paymentId");
        String idempotencyKey = InputValidator.requireKey(rawIdempotencyKey, "idempotencyKey");
        Money amount = RefundAmountValidator.requireRefundAmount(rawAmount, "amount");
        RefundBeginResult begin = steps.beginRefund(paymentId, idempotencyKey, amount);
        if (begin.replayed()) {
            return new RefundWriteResult(begin.refund(), true);
        }
        Refund created = begin.refund();
        RefundGatewayRequest request = new RefundGatewayRequest(begin.chargeId(), created.id(), created.amount());
        int maxAttempts = Math.max(1, settings.maxAttempts());
        Duration backoff = settings.initialBackoff();
        int attempts = 0;
        RefundGatewayOutcome outcome = RefundGatewayOutcome.transientError();
        while (attempts < maxAttempts) {
            attempts++;
            outcome = gateway.refund(request);
            if (!outcome.isTransient() || attempts >= maxAttempts) {
                break;
            }
            if (!sleepQuietly(backoff)) {
                outcome = RefundGatewayOutcome.transientError();
                break;
            }
            backoff = backoff.multipliedBy(2);
        }
        Refund settled = steps.completeRefundCall(created.paymentId(), created.id(), outcome);
        return new RefundWriteResult(settled, false);
    }

    public List<Refund> listByPayment(String rawPaymentId) {
        String paymentId = InputValidator.requireKey(rawPaymentId, "paymentId");
        payments.findById(paymentId).orElseThrow(() -> BillingException.notFound(paymentId));
        return refunds.findByPaymentId(paymentId);
    }

    private boolean sleepQuietly(Duration duration) {
        try {
            sleeper.sleep(duration);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
