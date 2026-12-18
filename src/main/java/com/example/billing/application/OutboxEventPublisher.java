package com.example.billing.application;

import com.example.billing.domain.OutboxEvent;

public interface OutboxEventPublisher {

    void publish(OutboxEvent event);
}
