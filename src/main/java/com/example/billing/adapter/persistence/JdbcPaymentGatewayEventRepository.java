package com.example.billing.adapter.persistence;

import com.example.billing.application.PaymentGatewayEventRepository;
import com.example.billing.domain.PaymentGatewayEvent;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Relational persistence adapter for deduplicating accepted gateway webhook events.
 */
public class JdbcPaymentGatewayEventRepository implements PaymentGatewayEventRepository {

    private static final String COLUMNS =
            "event_id, event_type, merchant_reference, charge_id, occurred_at, received_at";

    private final JdbcClient jdbc;

    public JdbcPaymentGatewayEventRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean insertIfAbsent(PaymentGatewayEvent event) {
        return JdbcRepositorySupport.tryInsertRow(
                jdbc,
                "payment_gateway_events",
                COLUMNS,
                event.eventId(),
                event.eventType(),
                event.merchantReference(),
                event.chargeId(),
                JdbcRepositorySupport.toUtc(event.occurredAt()),
                JdbcRepositorySupport.toUtc(event.receivedAt())
        );
    }
}
