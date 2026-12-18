package com.example.billing.application;

import com.example.billing.domain.WebhookOutcome;

public record WebhookAck(
        String eventId,
        WebhookOutcome outcome
) {
}
