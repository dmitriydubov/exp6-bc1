package com.example.billing.application;

import com.example.billing.domain.Money;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface PaymentRepository {

    Optional<Payment> findById(String id);

    Optional<Payment> findByIdForUpdate(String id);

    Optional<Payment> findByInvoiceAndIdempotencyKey(String invoiceId, String idempotencyKey);

    Optional<Payment> findPendingByInvoiceId(String invoiceId);

    List<Payment> findByInvoiceId(String invoiceId);

    List<Payment> findStuckPending(Instant cutoffInclusive, int limit);

    boolean insertIfAbsent(Payment payment);

    boolean completeSucceededFromPending(String id, String chargeId, Integer attempts, Instant updatedAt);

    boolean completeFailedFromPending(
            String id,
            String chargeId,
            String failureReason,
            Integer attempts,
            Instant updatedAt
    );

    boolean updatePendingAfterAttempt(String id, String chargeId, int attempts, Instant updatedAt);

    void updateRefunded(String id, Money refundedAmount, PaymentStatus status, Instant updatedAt);
}
