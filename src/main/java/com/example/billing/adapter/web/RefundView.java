package com.example.billing.adapter.web;

public record RefundView(
        String id,
        String paymentId,
        String amount,
        String status,
        String gatewayRefundId,
        String failureReason,
        String createdAt,
        String updatedAt,
        boolean replayed
) {
}
