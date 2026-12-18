package com.example.billing.application;

import com.example.billing.domain.Money;
import com.example.billing.domain.Refund;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RefundRepository {

    Optional<Refund> findById(String id);

    Optional<Refund> findByPaymentAndIdempotencyKey(String paymentId, String idempotencyKey);

    Money sumPendingByPayment(String paymentId);

    List<Refund> findByPaymentId(String paymentId);

    List<Refund> findStuckPending(Instant cutoffInclusive, int limit);

    boolean insertIfAbsent(Refund refund);

    boolean completeSucceededFromPending(String id, String gatewayRefundId, Instant updatedAt);

    boolean completeFailedFromPending(
            String id,
            String gatewayRefundId,
            String failureReason,
            Instant updatedAt
    );
}
