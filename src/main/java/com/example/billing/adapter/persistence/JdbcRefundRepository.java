package com.example.billing.adapter.persistence;

import com.example.billing.application.RefundRepository;
import com.example.billing.domain.Money;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Relational persistence adapter for payment refunds.
 */
public class JdbcRefundRepository implements RefundRepository {

    private static final String COLUMNS =
            "id, payment_id, idempotency_key, amount, status, gateway_refund_id, "
            + "failure_reason, created_at, updated_at";

    private final JdbcClient jdbc;

    public JdbcRefundRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Refund> findById(String id) {
        String sql = "SELECT " + COLUMNS + " FROM refunds WHERE id = :id";
        return JdbcRepositorySupport.queryOptional(jdbc, sql, Map.of("id", id), JdbcRefundRepository::mapRefund);
    }

    @Override
    public Optional<Refund> findByPaymentAndIdempotencyKey(String paymentId, String idempotencyKey) {
        String sql = "SELECT " + COLUMNS + " FROM refunds WHERE payment_id = :paymentId AND idempotency_key = :key";
        return JdbcRepositorySupport.queryOptional(
                jdbc, sql, JdbcRepositorySupport.params("paymentId", paymentId, "key", idempotencyKey),
                JdbcRefundRepository::mapRefund
        );
    }

    @Override
    public Money sumPendingByPayment(String paymentId) {
        BigDecimal sum = jdbc.sql(
                        "SELECT COALESCE(SUM(amount), 0) FROM refunds WHERE payment_id = :paymentId AND status = 'PENDING'")
                .param("paymentId", paymentId)
                .query(BigDecimal.class)
                .single();
        return Money.ofDecimal(sum);
    }

    @Override
    public List<Refund> findByPaymentId(String paymentId) {
        String sql = "SELECT " + COLUMNS + " FROM refunds WHERE payment_id = :paymentId ORDER BY seq ASC";
        return JdbcRepositorySupport.queryList(jdbc, sql, Map.of("paymentId", paymentId), JdbcRefundRepository::mapRefund);
    }

    @Override
    public List<Refund> findStuckPending(Instant cutoffInclusive, int limit) {
        String sql = "SELECT " + COLUMNS + " FROM refunds "
                + "WHERE status = 'PENDING' AND created_at <= :cutoff ORDER BY seq ASC LIMIT :limit";
        return JdbcRepositorySupport.queryList(
                jdbc, sql, JdbcRepositorySupport.params("cutoff", JdbcRepositorySupport.toUtc(cutoffInclusive), "limit", limit),
                JdbcRefundRepository::mapRefund
        );
    }

    @Override
    public boolean insertIfAbsent(Refund r) {
        return JdbcRepositorySupport.tryInsertRow(
                jdbc, "refunds", COLUMNS,
                r.id(), r.paymentId(), r.idempotencyKey(), r.amount().asBigDecimal(),
                r.status().name(), r.gatewayRefundId(), r.failureReason(),
                JdbcRepositorySupport.toUtc(r.createdAt()), JdbcRepositorySupport.toUtc(r.updatedAt())
        );
    }

    @Override
    public boolean completeSucceededFromPending(String id, String gatewayRefundId, Instant updatedAt) {
        String sql = "UPDATE refunds SET status = 'SUCCEEDED', gateway_refund_id = :gatewayRefundId, "
                + "updated_at = :updatedAt WHERE id = :id AND status = 'PENDING'";
        return JdbcRepositorySupport.execute(jdbc, sql, JdbcRepositorySupport.params(
                "gatewayRefundId", gatewayRefundId,
                "updatedAt", JdbcRepositorySupport.toUtc(updatedAt),
                "id", id
        )) == 1;
    }

    @Override
    public boolean completeFailedFromPending(String id, String gatewayRefundId, String failureReason, Instant updatedAt) {
        String setGatewayId = gatewayRefundId == null ? "" : ", gateway_refund_id = :gatewayRefundId";
        String sql = "UPDATE refunds SET status = 'FAILED', failure_reason = :failureReason"
                + setGatewayId + ", updated_at = :updatedAt WHERE id = :id AND status = 'PENDING'";
        Map<String, Object> params = JdbcRepositorySupport.params(
                "failureReason", failureReason, "updatedAt", JdbcRepositorySupport.toUtc(updatedAt), "id", id);
        if (gatewayRefundId != null) {
            params.put("gatewayRefundId", gatewayRefundId);
        }
        return JdbcRepositorySupport.execute(jdbc, sql, params) == 1;
    }

    private static Refund mapRefund(ResultSet rs) throws SQLException {
        return new Refund(
                rs.getString("id"),
                rs.getString("payment_id"),
                rs.getString("idempotency_key"),
                Money.ofDecimal(rs.getBigDecimal("amount")),
                RefundStatus.valueOf(rs.getString("status")),
                rs.getString("gateway_refund_id"),
                rs.getString("failure_reason"),
                JdbcRepositorySupport.readInstant(rs, "created_at"),
                JdbcRepositorySupport.readInstant(rs, "updated_at")
        );
    }
}
