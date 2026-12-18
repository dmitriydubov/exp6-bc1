package com.example.billing.application;

import com.example.billing.application.PaymentGatewayPort.ChargeGatewayOutcome;
import com.example.billing.application.PaymentGatewayPort.ChargeGatewayRequest;
import com.example.billing.domain.Payment;
import java.time.Duration;
import java.util.List;

/**
 * Orchestrates idempotent invoice payments outside database transactions with bounded retries.
 */
public class PaymentService {

    private final PaymentTransactionSteps steps;
    private final PaymentRepository payments;
    private final InvoiceRepository invoices;
    private final PaymentGatewayPort gateway;
    private final BackoffSleeper sleeper;
    private final GatewayClientSettings settings;

    public PaymentService(
            PaymentTransactionSteps steps,
            PaymentRepository payments,
            InvoiceRepository invoices,
            PaymentGatewayPort gateway,
            BackoffSleeper sleeper,
            GatewayClientSettings settings
    ) {
        this.steps = steps;
        this.payments = payments;
        this.invoices = invoices;
        this.gateway = gateway;
        this.sleeper = sleeper;
        this.settings = settings;
    }

    public PaymentWriteResult pay(String rawInvoiceId, String rawIdempotencyKey) {
        String invoiceId = InputValidator.requireKey(rawInvoiceId, "invoiceId");
        String idempotencyKey = InputValidator.requireKey(rawIdempotencyKey, "idempotencyKey");
        PaymentWriteResult begin = steps.beginPayment(invoiceId, idempotencyKey);
        if (begin.replayed()) {
            return begin;
        }
        Payment created = begin.payment();
        ChargeGatewayRequest request = new ChargeGatewayRequest(
                created.id(),
                created.amount(),
                settings.currency(),
                "Invoice " + created.invoiceId()
        );
        int maxAttempts = Math.max(1, settings.maxAttempts());
        Duration backoff = settings.initialBackoff();
        int attempts = 0;
        ChargeGatewayOutcome outcome = ChargeGatewayOutcome.transientError();
        while (attempts < maxAttempts) {
            attempts++;
            outcome = gateway.charge(request);
            if (!outcome.isTransient() || attempts >= maxAttempts) {
                break;
            }
            if (!sleepQuietly(backoff)) {
                outcome = ChargeGatewayOutcome.transientError();
                break;
            }
            backoff = backoff.multipliedBy(2);
        }
        Payment settled = steps.completeChargeCall(created.invoiceId(), created.id(), outcome, attempts);
        return new PaymentWriteResult(settled, false);
    }

    public Payment getById(String rawPaymentId) {
        String paymentId = InputValidator.requireKey(rawPaymentId, "paymentId");
        return payments.findById(paymentId).orElseThrow(() -> BillingException.notFound(paymentId));
    }

    public List<Payment> listByInvoice(String rawInvoiceId) {
        String invoiceId = InputValidator.requireKey(rawInvoiceId, "invoiceId");
        invoices.findById(invoiceId).orElseThrow(() -> BillingException.notFound(invoiceId));
        return payments.findByInvoiceId(invoiceId);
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
