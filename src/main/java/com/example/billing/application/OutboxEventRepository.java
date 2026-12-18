package com.example.billing.application;

import com.example.billing.domain.OutboxEvent;
import java.time.Instant;
import java.util.List;

public interface OutboxEventRepository {

    void insert(OutboxEvent event);

    List<OutboxEvent> findUnpublished(int limit);

    boolean markPublished(String id, Instant publishedAt);
}
