package com.example.billing.adapter.web;

import com.example.billing.application.PaymentWriteResult;
import com.example.billing.application.ReconciliationResult;
import com.example.billing.application.RefundWriteResult;
import com.example.billing.application.WebhookAck;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import org.springframework.http.HttpStatus;

/**
 * Maps payment, refund, webhook, and reconciliation domain results to HTTP views and status codes.
 */
public final class PaymentViewMapper {

    private PaymentViewMapper() {
    }

    public static PaymentView toPaymentView(Payment payment, boolean replayed) {
        return new PaymentView(
                payment.id(),
                payment.invoiceId(),
                payment.accountId(),
                payment.amount().toString(),
                payment.refundedAmount().toString(),
                payment.status().name(),
                payment.chargeId(),
                payment.failureReason(),
                payment.attempts(),
                payment.createdAt().toString(),
                payment.updatedAt().toString(),
                replayed
        );
    }

    public static RefundView toRefundView(Refund refund, boolean replayed) {
        return new RefundView(
                refund.id(),
                refund.paymentId(),
                refund.amount().toString(),
                refund.status().name(),
                refund.gatewayRefundId(),
                refund.failureReason(),
                refund.createdAt().toString(),
                refund.updatedAt().toString(),
                replayed
        );
    }

    public static WebhookAckView toWebhookAckView(WebhookAck ack) {
        return new WebhookAckView(ack.eventId(), ack.outcome().name());
    }

    public static ReconcileResultView toReconcileView(ReconciliationResult result) {
        return new ReconcileResultView(
                result.checked(),
                result.succeeded(),
                result.failed(),
                result.stillPending()
        );
    }

    public static HttpStatus resolvePaymentStatus(PaymentWriteResult result) {
        if (result.replayed()) {
            return HttpStatus.OK;
        }
        return result.payment().status() == PaymentStatus.PENDING ? HttpStatus.ACCEPTED : HttpStatus.CREATED;
    }

    public static HttpStatus resolveRefundStatus(RefundWriteResult result) {
        if (result.replayed()) {
            return HttpStatus.OK;
        }
        return result.refund().status() == RefundStatus.PENDING ? HttpStatus.ACCEPTED : HttpStatus.CREATED;
    }
}
