package com.example.billing.adapter.web;

public record PaymentView(
        String id,
        String invoiceId,
        String accountId,
        String amount,
        String refundedAmount,
        String status,
        String chargeId,
        String failureReason,
        int attempts,
        String createdAt,
        String updatedAt,
        boolean replayed
) {
}
