package com.example.billing.application;

import com.example.billing.domain.Invoice;
import com.example.billing.domain.Money;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Builds deterministic JSON payloads for transactional outbox events without framework dependencies.
 */
public final class OutboxPayloads {

    private OutboxPayloads() {
    }

    public static String invoicePaid(Invoice invoice, String paymentId, Instant paidAt) {
        return jsonObject(
                "invoiceId", invoice.id(),
                "accountId", invoice.accountId(),
                "subscriptionId", invoice.subscriptionId(),
                "paymentId", paymentId,
                "amount", invoice.total().toString(),
                "paidAt", paidAt.toString()
        );
    }

    public static String paymentFailed(String paymentId, String invoiceId, String reason) {
        return jsonObject(
                "paymentId", paymentId,
                "invoiceId", invoiceId,
                "reason", reason
        );
    }

    public static String paymentRefunded(String paymentId, String refundId, Money amount, Money refundedTotal) {
        return jsonObject(
                "paymentId", paymentId,
                "refundId", refundId,
                "amount", amount.toString(),
                "refundedTotal", refundedTotal.toString()
        );
    }

    private static String jsonObject(String... pairs) {
        StringBuilder sb = new StringBuilder(128);
        sb.append('{');
        for (int i = 0; i < pairs.length; i += 2) {
            if (i > 0) {
                sb.append(',');
            }
            appendJsonString(sb, pairs[i]);
            sb.append(':');
            appendJsonString(sb, pairs[i + 1]);
        }
        sb.append('}');
        return sb.toString();
    }

    private static void appendJsonString(StringBuilder sb, String value) {
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append("\\u00").append(HexFormat.of().toHexDigits((byte) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        sb.append('"');
    }
}
