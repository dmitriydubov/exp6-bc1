package com.example.billing.domain;

import java.time.Instant;

public record OutboxEvent(
        String id,
        long seq,
        String aggregateType,
        String aggregateId,
        String eventType,
        String payload,
        Instant createdAt,
        Instant publishedAt
) {
    public static OutboxEvent unpublished(
            String id,
            String aggregateType,
            String aggregateId,
            String eventType,
            String payload,
            Instant createdAt
    ) {
        return new OutboxEvent(id, 0L, aggregateType, aggregateId, eventType, payload, createdAt, null);
    }
}
