package com.example.billing.application;

import com.example.billing.application.WebhookPayloadParser.ParsedWebhookEvent;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentGatewayEvent;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.WebhookOutcome;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.transaction.annotation.Transactional;

/**
 * Atomic deduplication and state transition for verified payment gateway webhook deliveries.
 */
public class WebhookTransactionSteps {

    public static final String TYPE_CHARGE_SUCCEEDED = "charge.succeeded";
    public static final String TYPE_CHARGE_DECLINED = "charge.declined";

    private final PaymentGatewayEventRepository gatewayEvents;
    private final InvoiceRepository invoices;
    private final PaymentRepository payments;
    private final PaymentTransactionSteps paymentSteps;
    private final Clock clock;

    public WebhookTransactionSteps(
            PaymentGatewayEventRepository gatewayEvents,
            InvoiceRepository invoices,
            PaymentRepository payments,
            PaymentTransactionSteps paymentSteps,
            Clock clock
    ) {
        this.gatewayEvents = gatewayEvents;
        this.invoices = invoices;
        this.payments = payments;
        this.paymentSteps = paymentSteps;
        this.clock = clock;
    }

    @Transactional
    public WebhookAck apply(ParsedWebhookEvent event) {
        Instant now = clock.instant();
        PaymentGatewayEvent record = new PaymentGatewayEvent(
                event.eventId(),
                event.type(),
                event.merchantReference(),
                event.chargeId(),
                event.occurredAt(),
                now
        );
        if (!gatewayEvents.insertIfAbsent(record)) {
            return new WebhookAck(event.eventId(), WebhookOutcome.DUPLICATE);
        }
        Optional<Payment> lookup = payments.findById(event.merchantReference());
        if (lookup.isEmpty()) {
            return new WebhookAck(event.eventId(), WebhookOutcome.UNKNOWN_PAYMENT);
        }
        Invoice invoice = invoices.findByIdForUpdate(lookup.get().invoiceId()).orElseThrow();
        Payment current = payments.findById(lookup.get().id()).orElseThrow();
        if (current.status() != PaymentStatus.PENDING) {
            return new WebhookAck(event.eventId(), WebhookOutcome.ALREADY_FINAL);
        }
        final boolean applied;
        if (TYPE_CHARGE_SUCCEEDED.equals(event.type())) {
            applied = paymentSteps.applySucceeded(
                    invoice, current.id(), event.chargeId(), null, event.occurredAt(), now);
        } else {
            String suffix = event.declineCode() == null ? "" : event.declineCode();
            applied = paymentSteps.applyFailed(
                    invoice, current.id(), event.chargeId(), "DECLINED:" + suffix, null, now);
        }
        return new WebhookAck(event.eventId(), applied ? WebhookOutcome.APPLIED : WebhookOutcome.ALREADY_FINAL);
    }
}
