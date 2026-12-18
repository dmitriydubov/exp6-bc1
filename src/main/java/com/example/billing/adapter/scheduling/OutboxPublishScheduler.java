package com.example.billing.adapter.scheduling;

import com.example.billing.application.OutboxPublishService;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Periodic background trigger for publishing pending transactional outbox events.
 */
public class OutboxPublishScheduler {

    private final OutboxPublishService outboxPublishService;

    public OutboxPublishScheduler(OutboxPublishService outboxPublishService) {
        this.outboxPublishService = outboxPublishService;
    }

    @Scheduled(
            fixedDelayString = "${billing.outbox.publish-interval}",
            initialDelayString = "${billing.outbox.publish-interval}"
    )
    public void publish() {
        outboxPublishService.publishNextBatch();
    }
}
