package com.example.billing.domain;

import java.time.Instant;

public record Payment(
        String id,
        String invoiceId,
        String accountId,
        String idempotencyKey,
        Money amount,
        Money refundedAmount,
        PaymentStatus status,
        String chargeId,
        String failureReason,
        int attempts,
        Instant createdAt,
        Instant updatedAt
) {
}
