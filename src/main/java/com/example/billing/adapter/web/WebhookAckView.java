package com.example.billing.adapter.web;

public record WebhookAckView(
        String eventId,
        String outcome
) {
}
