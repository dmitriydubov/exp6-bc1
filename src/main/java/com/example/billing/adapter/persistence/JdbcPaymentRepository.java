package com.example.billing.adapter.persistence;

import com.example.billing.application.PaymentRepository;
import com.example.billing.domain.Money;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Relational persistence adapter for invoice payments with pessimistic locking and conditional transitions.
 */
public class JdbcPaymentRepository implements PaymentRepository {

    private static final String COLUMNS =
            "id, invoice_id, account_id, idempotency_key, amount, refunded_amount, "
            + "status, charge_id, failure_reason, attempts, created_at, updated_at";

    private final JdbcClient jdbc;

    public JdbcPaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Payment> findById(String id) {
        String sql = "SELECT " + COLUMNS + " FROM payments WHERE id = :id";
        return JdbcRepositorySupport.queryOptional(jdbc, sql, Map.of("id", id), JdbcPaymentRepository::mapPayment);
    }

    @Override
    public Optional<Payment> findByIdForUpdate(String id) {
        String sql = "SELECT " + COLUMNS + " FROM payments WHERE id = :id FOR UPDATE";
        return JdbcRepositorySupport.queryOptional(jdbc, sql, Map.of("id", id), JdbcPaymentRepository::mapPayment);
    }

    @Override
    public Optional<Payment> findByInvoiceAndIdempotencyKey(String invoiceId, String idempotencyKey) {
        String sql = "SELECT " + COLUMNS + " FROM payments WHERE invoice_id = :invoiceId AND idempotency_key = :key";
        return JdbcRepositorySupport.queryOptional(
                jdbc, sql, JdbcRepositorySupport.params("invoiceId", invoiceId, "key", idempotencyKey),
                JdbcPaymentRepository::mapPayment
        );
    }

    @Override
    public Optional<Payment> findPendingByInvoiceId(String invoiceId) {
        String sql = "SELECT " + COLUMNS + " FROM payments WHERE invoice_id = :invoiceId AND status = 'PENDING' ORDER BY seq ASC LIMIT 1";
        return JdbcRepositorySupport.queryOptional(jdbc, sql, Map.of("invoiceId", invoiceId), JdbcPaymentRepository::mapPayment);
    }

    @Override
    public List<Payment> findByInvoiceId(String invoiceId) {
        String sql = "SELECT " + COLUMNS + " FROM payments WHERE invoice_id = :invoiceId ORDER BY seq ASC";
        return JdbcRepositorySupport.queryList(jdbc, sql, Map.of("invoiceId", invoiceId), JdbcPaymentRepository::mapPayment);
    }

    @Override
    public List<Payment> findStuckPending(Instant cutoffInclusive, int limit) {
        String sql = "SELECT " + COLUMNS + " FROM payments "
                + "WHERE status = 'PENDING' AND created_at <= :cutoff ORDER BY seq ASC LIMIT :limit";
        return JdbcRepositorySupport.queryList(
                jdbc, sql, JdbcRepositorySupport.params("cutoff", JdbcRepositorySupport.toUtc(cutoffInclusive), "limit", limit),
                JdbcPaymentRepository::mapPayment
        );
    }

    @Override
    public boolean insertIfAbsent(Payment p) {
        return JdbcRepositorySupport.tryInsertRow(
                jdbc, "payments", COLUMNS,
                p.id(), p.invoiceId(), p.accountId(), p.idempotencyKey(),
                p.amount().asBigDecimal(), p.refundedAmount().asBigDecimal(),
                p.status().name(), p.chargeId(), p.failureReason(), p.attempts(),
                JdbcRepositorySupport.toUtc(p.createdAt()), JdbcRepositorySupport.toUtc(p.updatedAt())
        );
    }

    @Override
    public boolean completeSucceededFromPending(String id, String chargeId, Integer attempts, Instant updatedAt) {
        if (attempts == null) {
            String sql = "UPDATE payments SET status = 'SUCCEEDED', charge_id = :chargeId, updated_at = :updatedAt "
                    + "WHERE id = :id AND status = 'PENDING'";
            return JdbcRepositorySupport.execute(jdbc, sql, JdbcRepositorySupport.params(
                    "chargeId", chargeId, "updatedAt", JdbcRepositorySupport.toUtc(updatedAt), "id", id)) == 1;
        }
        String sql = "UPDATE payments SET status = 'SUCCEEDED', charge_id = :chargeId, attempts = :attempts, "
                + "updated_at = :updatedAt WHERE id = :id AND status = 'PENDING'";
        return JdbcRepositorySupport.execute(jdbc, sql, JdbcRepositorySupport.params(
                "chargeId", chargeId, "attempts", attempts,
                "updatedAt", JdbcRepositorySupport.toUtc(updatedAt), "id", id)) == 1;
    }

    @Override
    public boolean completeFailedFromPending(
            String id, String chargeId, String failureReason, Integer attempts, Instant updatedAt
    ) {
        String setAttempts = attempts == null ? "" : ", attempts = :attempts";
        String setCharge = chargeId == null ? "" : ", charge_id = :chargeId";
        String sql = "UPDATE payments SET status = 'FAILED', failure_reason = :failureReason"
                + setCharge + setAttempts + ", updated_at = :updatedAt WHERE id = :id AND status = 'PENDING'";
        Map<String, Object> params = JdbcRepositorySupport.params(
                "failureReason", failureReason, "updatedAt", JdbcRepositorySupport.toUtc(updatedAt), "id", id);
        if (chargeId != null) {
            params.put("chargeId", chargeId);
        }
        if (attempts != null) {
            params.put("attempts", attempts);
        }
        return JdbcRepositorySupport.execute(jdbc, sql, params) == 1;
    }

    @Override
    public boolean updatePendingAfterAttempt(String id, String chargeId, int attempts, Instant updatedAt) {
        String setCharge = chargeId == null ? "" : "charge_id = :chargeId, ";
        String sql = "UPDATE payments SET " + setCharge + "attempts = :attempts, updated_at = :updatedAt "
                + "WHERE id = :id AND status = 'PENDING'";
        Map<String, Object> params = JdbcRepositorySupport.params(
                "attempts", attempts, "updatedAt", JdbcRepositorySupport.toUtc(updatedAt), "id", id);
        if (chargeId != null) {
            params.put("chargeId", chargeId);
        }
        return JdbcRepositorySupport.execute(jdbc, sql, params) == 1;
    }

    @Override
    public void updateRefunded(String id, Money refundedAmount, PaymentStatus status, Instant updatedAt) {
        String sql = "UPDATE payments SET refunded_amount = :refundedAmount, status = :status, updated_at = :updatedAt "
                + "WHERE id = :id";
        JdbcRepositorySupport.execute(jdbc, sql, JdbcRepositorySupport.params(
                "refundedAmount", refundedAmount.asBigDecimal(),
                "status", status.name(),
                "updatedAt", JdbcRepositorySupport.toUtc(updatedAt),
                "id", id
        ));
    }

    private static Payment mapPayment(ResultSet rs) throws SQLException {
        return new Payment(
                rs.getString("id"),
                rs.getString("invoice_id"),
                rs.getString("account_id"),
                rs.getString("idempotency_key"),
                Money.ofDecimal(rs.getBigDecimal("amount")),
                Money.ofDecimal(rs.getBigDecimal("refunded_amount")),
                PaymentStatus.valueOf(rs.getString("status")),
                rs.getString("charge_id"),
                rs.getString("failure_reason"),
                rs.getInt("attempts"),
                JdbcRepositorySupport.readInstant(rs, "created_at"),
                JdbcRepositorySupport.readInstant(rs, "updated_at")
        );
    }
}
