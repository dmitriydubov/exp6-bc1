package com.example.billing.adapter.persistence;

import com.example.billing.application.InvoiceRepository;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceKind;
import com.example.billing.domain.InvoiceLine;
import com.example.billing.domain.InvoiceLineType;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.Money;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Relational persistence adapter for invoices and ordered invoice line items.
 */
public class JdbcInvoiceRepository implements InvoiceRepository {

    private static final String SELECT_COLS =
            "SELECT id, subscription_id, account_id, kind, period_start, period_end, "
            + "subtotal, total, status, issued_at, paid_at FROM invoices";

    private final JdbcClient jdbc;

    public JdbcInvoiceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Invoice> findById(String id) {
        return JdbcRepositorySupport.queryOptional(jdbc, SELECT_COLS + " WHERE id = :id", Map.of("id", id), this::mapInvoice);
    }

    @Override
    public Optional<Invoice> findByIdForUpdate(String id) {
        return JdbcRepositorySupport.queryOptional(
                jdbc, SELECT_COLS + " WHERE id = :id FOR UPDATE", Map.of("id", id), this::mapInvoice);
    }

    @Override
    public List<Invoice> findByAccount(String accountId) {
        String sql = SELECT_COLS + " WHERE account_id = :accountId ORDER BY issued_at ASC, id ASC";
        return JdbcRepositorySupport.queryList(jdbc, sql, Map.of("accountId", accountId), this::mapInvoice);
    }

    @Override
    public List<Invoice> findBySubscription(String subscriptionId) {
        String sql = SELECT_COLS + " WHERE subscription_id = :subId ORDER BY issued_at ASC, id ASC";
        return JdbcRepositorySupport.queryList(jdbc, sql, Map.of("subId", subscriptionId), this::mapInvoice);
    }

    @Override
    public void insert(Invoice invoice) {
        String cols = "id, subscription_id, account_id, kind, period_start, period_end, "
                + "subtotal, total, status, issued_at, paid_at";
        JdbcRepositorySupport.insertRow(
                jdbc,
                "invoices",
                cols,
                invoice.id(),
                invoice.subscriptionId(),
                invoice.accountId(),
                invoice.kind().name(),
                invoice.periodStart(),
                invoice.periodEnd(),
                invoice.subtotal().asBigDecimal(),
                invoice.total().asBigDecimal(),
                invoice.status().name(),
                JdbcRepositorySupport.toUtc(invoice.issuedAt()),
                JdbcRepositorySupport.toUtc(invoice.paidAt())
        );
        insertLines(invoice.id(), invoice.lines());
    }

    @Override
    public void updateStatus(String id, InvoiceStatus status, Instant paidAt) {
        JdbcRepositorySupport.execute(jdbc, "UPDATE invoices SET status = :status, paid_at = :paidAt WHERE id = :id",
                JdbcRepositorySupport.params("status", status.name(), "paidAt", JdbcRepositorySupport.toUtc(paidAt), "id", id));
    }

    @Override
    public boolean updateStatusIfOpen(String id, InvoiceStatus status, Instant paidAt) {
        int rows = JdbcRepositorySupport.execute(
                jdbc,
                "UPDATE invoices SET status = :status, paid_at = :paidAt WHERE id = :id AND status = 'OPEN'",
                JdbcRepositorySupport.params("status", status.name(), "paidAt", JdbcRepositorySupport.toUtc(paidAt), "id", id)
        );
        return rows == 1;
    }

    private void insertLines(String invoiceId, List<InvoiceLine> lines) {
        String cols = "invoice_id, line_order, line_type, description, quantity, unit_price, amount";
        for (int index = 0; index < lines.size(); index++) {
            InvoiceLine line = lines.get(index);
            JdbcRepositorySupport.insertRow(
                    jdbc,
                    "invoice_lines",
                    cols,
                    invoiceId,
                    index,
                    line.type().name(),
                    line.description(),
                    line.quantity(),
                    line.unitPrice().asBigDecimal(),
                    line.amount().asBigDecimal()
            );
        }
    }

    private Invoice mapInvoice(ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        return new Invoice(
                id,
                rs.getString("subscription_id"),
                rs.getString("account_id"),
                InvoiceKind.valueOf(rs.getString("kind")),
                rs.getObject("period_start", LocalDate.class),
                rs.getObject("period_end", LocalDate.class),
                loadLines(id),
                Money.ofDecimal(rs.getBigDecimal("subtotal")),
                Money.ofDecimal(rs.getBigDecimal("total")),
                InvoiceStatus.valueOf(rs.getString("status")),
                JdbcRepositorySupport.readInstant(rs, "issued_at"),
                JdbcRepositorySupport.readInstant(rs, "paid_at")
        );
    }

    private List<InvoiceLine> loadLines(String invoiceId) {
        String sql = "SELECT line_type, description, quantity, unit_price, amount "
                + "FROM invoice_lines WHERE invoice_id = :invoiceId ORDER BY line_order ASC";
        return JdbcRepositorySupport.queryList(jdbc, sql, Map.of("invoiceId", invoiceId), JdbcInvoiceRepository::mapLine);
    }

    private static InvoiceLine mapLine(ResultSet rs) throws SQLException {
        return new InvoiceLine(
                InvoiceLineType.valueOf(rs.getString("line_type")),
                rs.getString("description"),
                rs.getLong("quantity"),
                Money.ofDecimal(rs.getBigDecimal("unit_price")),
                Money.ofDecimal(rs.getBigDecimal("amount"))
        );
    }
}
