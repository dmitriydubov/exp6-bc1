package com.example.billing.adapter.web;

public record CreateRefundRequest(String idempotencyKey, String amount) {
}
