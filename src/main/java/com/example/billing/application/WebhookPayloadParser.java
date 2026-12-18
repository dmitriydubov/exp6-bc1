package com.example.billing.application;

import java.time.Instant;

public interface WebhookPayloadParser {

    record ParsedWebhookEvent(
            String eventId,
            String type,
            String chargeId,
            String merchantReference,
            Instant occurredAt,
            String declineCode
    ) {
    }

    ParsedWebhookEvent parse(byte[] rawBody);
}
