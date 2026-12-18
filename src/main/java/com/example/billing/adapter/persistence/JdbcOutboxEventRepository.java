package com.example.billing.adapter.persistence;

import com.example.billing.application.OutboxEventRepository;
import com.example.billing.domain.OutboxEvent;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Relational persistence adapter for transactional outbox events.
 */
public class JdbcOutboxEventRepository implements OutboxEventRepository {

    private static final String INSERT_COLUMNS =
            "id, aggregate_type, aggregate_id, event_type, payload, created_at, published_at";
    private static final String SELECT_COLUMNS =
            "id, seq, aggregate_type, aggregate_id, event_type, payload, created_at, published_at";

    private final JdbcClient jdbc;

    public JdbcOutboxEventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void insert(OutboxEvent event) {
        JdbcRepositorySupport.insertRow(
                jdbc,
                "outbox_events",
                INSERT_COLUMNS,
                event.id(),
                event.aggregateType(),
                event.aggregateId(),
                event.eventType(),
                event.payload(),
                JdbcRepositorySupport.toUtc(event.createdAt()),
                JdbcRepositorySupport.toUtc(event.publishedAt())
        );
    }

    @Override
    public List<OutboxEvent> findUnpublished(int limit) {
        String sql = "SELECT " + SELECT_COLUMNS + " FROM outbox_events "
                + "WHERE published_at IS NULL ORDER BY seq ASC LIMIT :limit";
        return JdbcRepositorySupport.queryList(jdbc, sql, Map.of("limit", limit), JdbcOutboxEventRepository::mapOutbox);
    }

    @Override
    public boolean markPublished(String id, Instant publishedAt) {
        String sql = "UPDATE outbox_events SET published_at = :publishedAt WHERE id = :id AND published_at IS NULL";
        int rows = JdbcRepositorySupport.execute(
                jdbc, sql, JdbcRepositorySupport.params("publishedAt", JdbcRepositorySupport.toUtc(publishedAt), "id", id));
        return rows == 1;
    }

    private static OutboxEvent mapOutbox(ResultSet rs) throws SQLException {
        return new OutboxEvent(
                rs.getString("id"),
                rs.getLong("seq"),
                rs.getString("aggregate_type"),
                rs.getString("aggregate_id"),
                rs.getString("event_type"),
                rs.getString("payload"),
                JdbcRepositorySupport.readInstant(rs, "created_at"),
                JdbcRepositorySupport.readInstant(rs, "published_at")
        );
    }
}
