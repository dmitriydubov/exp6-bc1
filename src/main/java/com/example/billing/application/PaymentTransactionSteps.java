package com.example.billing.application;

import com.example.billing.application.PaymentGatewayPort.ChargeGatewayOutcome;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.Money;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.transaction.annotation.Transactional;

/**
 * Short transactional persistence steps for payment creation and outcome settlement.
 */
public class PaymentTransactionSteps {

    private static final String AGGREGATE_INVOICE = "INVOICE";
    private static final String AGGREGATE_PAYMENT = "PAYMENT";

    private final InvoiceRepository invoices;
    private final PaymentRepository payments;
    private final OutboxEventRepository outbox;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;

    public PaymentTransactionSteps(
            InvoiceRepository invoices,
            PaymentRepository payments,
            OutboxEventRepository outbox,
            AuditService audit,
            IdGenerator ids,
            Clock clock
    ) {
        this.invoices = invoices;
        this.payments = payments;
        this.outbox = outbox;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
    }

    @Transactional
    public PaymentWriteResult beginPayment(String invoiceId, String idempotencyKey) {
        Invoice invoice = invoices.findByIdForUpdate(invoiceId)
                .orElseThrow(() -> BillingException.notFound(invoiceId));
        Optional<Payment> existing = payments.findByInvoiceAndIdempotencyKey(invoiceId, idempotencyKey);
        if (existing.isPresent()) {
            return new PaymentWriteResult(existing.get(), true);
        }
        if (invoice.status() != InvoiceStatus.OPEN) {
            throw BillingException.unprocessable("INVOICE_NOT_OPEN", invoice.status().name());
        }
        Optional<Payment> pending = payments.findPendingByInvoiceId(invoiceId);
        if (pending.isPresent()) {
            throw BillingException.conflict("PAYMENT_IN_PROGRESS", pending.get().id());
        }
        Instant now = clock.instant();
        Payment candidate = new Payment(
                ids.nextId(), invoice.id(), invoice.accountId(), idempotencyKey,
                invoice.total(), Money.ZERO, PaymentStatus.PENDING, null, null, 0, now, now
        );
        if (!payments.insertIfAbsent(candidate)) {
            Payment raced = payments.findByInvoiceAndIdempotencyKey(invoiceId, idempotencyKey)
                    .orElseThrow(() -> BillingException.conflict("IDEMPOTENCY_CONFLICT", idempotencyKey));
            return new PaymentWriteResult(raced, true);
        }
        return new PaymentWriteResult(candidate, false);
    }

    @Transactional
    public Payment completeChargeCall(String invoiceId, String paymentId, ChargeGatewayOutcome outcome, int attempts) {
        Invoice invoice = invoices.findByIdForUpdate(invoiceId)
                .orElseThrow(() -> BillingException.notFound(invoiceId));
        Instant now = clock.instant();
        switch (outcome.kind()) {
            case SUCCEEDED -> applySucceeded(invoice, paymentId, outcome.chargeId(), attempts, now, now);
            case FAILED -> applyFailed(invoice, paymentId, outcome.chargeId(), outcome.failureReason(), attempts, now);
            case PENDING -> payments.updatePendingAfterAttempt(paymentId, outcome.chargeId(), attempts, now);
            case TRANSIENT_ERROR -> payments.updatePendingAfterAttempt(paymentId, null, attempts, now);
        }
        return payments.findById(paymentId).orElseThrow();
    }

    @Transactional
    public boolean reconcileSucceeded(String invoiceId, String paymentId, String chargeId) {
        Invoice invoice = invoices.findByIdForUpdate(invoiceId).orElseThrow();
        Instant now = clock.instant();
        return applySucceeded(invoice, paymentId, chargeId, null, now, now);
    }

    @Transactional
    public boolean reconcileFailed(String invoiceId, String paymentId, String chargeId, String reason) {
        Invoice invoice = invoices.findByIdForUpdate(invoiceId).orElseThrow();
        Instant now = clock.instant();
        return applyFailed(invoice, paymentId, chargeId, reason, null, now);
    }

    boolean applySucceeded(
            Invoice invoice, String paymentId, String chargeId, Integer attempts, Instant paidAt, Instant now
    ) {
        if (!payments.completeSucceededFromPending(paymentId, chargeId, attempts, now)) {
            return false;
        }
        invoices.updateStatusIfOpen(invoice.id(), InvoiceStatus.PAID, paidAt);
        String payload = OutboxPayloads.invoicePaid(invoice, paymentId, paidAt);
        outbox.insert(OutboxEvent.unpublished(ids.nextId(), AGGREGATE_INVOICE, invoice.id(), "INVOICE_PAID", payload, now));
        audit.append(AGGREGATE_PAYMENT, paymentId, "PAYMENT_SUCCEEDED",
                "invoiceId=" + invoice.id() + ",amount=" + invoice.total() + ",chargeId=" + chargeId);
        audit.append(AGGREGATE_INVOICE, invoice.id(), "INVOICE_PAID", "total=" + invoice.total());
        return true;
    }

    boolean applyFailed(
            Invoice invoice, String paymentId, String chargeId, String reason, Integer attempts, Instant now
    ) {
        if (!payments.completeFailedFromPending(paymentId, chargeId, reason, attempts, now)) {
            return false;
        }
        String payload = OutboxPayloads.paymentFailed(paymentId, invoice.id(), reason);
        outbox.insert(OutboxEvent.unpublished(ids.nextId(), AGGREGATE_PAYMENT, paymentId, "PAYMENT_FAILED", payload, now));
        return true;
    }
}
