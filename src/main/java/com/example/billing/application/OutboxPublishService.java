package com.example.billing.application;

import com.example.billing.domain.OutboxEvent;
import java.time.Clock;
import java.util.List;

/**
 * Publishes pending outbox events in sequence order outside database transactions.
 */
public class OutboxPublishService {

    private static final int BATCH_LIMIT = 100;

    private final OutboxEventRepository outbox;
    private final OutboxEventPublisher publisher;
    private final Clock clock;

    public OutboxPublishService(
            OutboxEventRepository outbox,
            OutboxEventPublisher publisher,
            Clock clock
    ) {
        this.outbox = outbox;
        this.publisher = publisher;
        this.clock = clock;
    }

    public int publishNextBatch() {
        List<OutboxEvent> batch = outbox.findUnpublished(BATCH_LIMIT);
        int publishedCount = 0;
        for (OutboxEvent event : batch) {
            try {
                publisher.publish(event);
            } catch (RuntimeException ex) {
                break;
            }
            if (outbox.markPublished(event.id(), clock.instant())) {
                publishedCount++;
            }
        }
        return publishedCount;
    }
}
