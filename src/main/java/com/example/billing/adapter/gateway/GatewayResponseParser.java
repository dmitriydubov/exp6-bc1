package com.example.billing.adapter.gateway;

import com.example.billing.application.PaymentGatewayPort.ChargeGatewayOutcome;
import com.example.billing.application.PaymentGatewayPort.ChargeStatusOutcome;
import com.example.billing.application.PaymentGatewayPort.RefundGatewayOutcome;
import com.example.billing.application.PaymentGatewayPort.RefundStatusOutcome;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeType;

/**
 * Classifies HTTP status codes and parses JSON responses from the external payment gateway.
 */
final class GatewayResponseParser {

    private static final int MAX_FIELD_LEN = 200;

    private final JsonMapper json;

    GatewayResponseParser(JsonMapper json) {
        this.json = json;
    }

    ChargeGatewayOutcome parseChargePost(int statusCode, byte[] body) {
        if (statusCode == 400 || statusCode == 409 || statusCode == 422) {
            return ChargeGatewayOutcome.failed(null, "GATEWAY_REJECTED:" + statusCode);
        }
        if (statusCode != 201) {
            return ChargeGatewayOutcome.transientError();
        }
        ParsedCharge parsed = parseChargeJson(body);
        if (parsed == null) {
            return ChargeGatewayOutcome.transientError();
        }
        return switch (parsed.status()) {
            case "SUCCEEDED" -> ChargeGatewayOutcome.succeeded(parsed.chargeId());
            case "PENDING" -> ChargeGatewayOutcome.pending(parsed.chargeId());
            case "DECLINED" -> ChargeGatewayOutcome.failed(parsed.chargeId(), "DECLINED:" + parsed.declineSuffix());
            default -> ChargeGatewayOutcome.transientError();
        };
    }

    ChargeStatusOutcome parseChargeGet(int statusCode, byte[] body) {
        if (statusCode == 404) {
            return new ChargeStatusOutcome(ChargeStatusOutcome.Kind.NOT_FOUND, null, "NOT_CHARGED");
        }
        if (statusCode != 200) {
            return new ChargeStatusOutcome(ChargeStatusOutcome.Kind.TRANSIENT_ERROR, null, null);
        }
        ParsedCharge parsed = parseChargeJson(body);
        if (parsed == null) {
            return new ChargeStatusOutcome(ChargeStatusOutcome.Kind.TRANSIENT_ERROR, null, null);
        }
        return switch (parsed.status()) {
            case "SUCCEEDED" -> new ChargeStatusOutcome(ChargeStatusOutcome.Kind.SUCCEEDED, parsed.chargeId(), null);
            case "PENDING" -> new ChargeStatusOutcome(ChargeStatusOutcome.Kind.PENDING, parsed.chargeId(), null);
            case "DECLINED" -> new ChargeStatusOutcome(
                    ChargeStatusOutcome.Kind.FAILED, parsed.chargeId(), "DECLINED:" + parsed.declineSuffix());
            default -> new ChargeStatusOutcome(ChargeStatusOutcome.Kind.TRANSIENT_ERROR, null, null);
        };
    }

    RefundGatewayOutcome parseRefundPost(int statusCode, byte[] body) {
        if (statusCode == 400 || statusCode == 409 || statusCode == 422) {
            return RefundGatewayOutcome.failed(null, "GATEWAY_REJECTED:" + statusCode);
        }
        if (statusCode != 201) {
            return RefundGatewayOutcome.transientError();
        }
        ParsedRefund parsed = parseRefundJson(body);
        if (parsed == null) {
            return RefundGatewayOutcome.transientError();
        }
        return switch (parsed.status()) {
            case "SUCCEEDED" -> RefundGatewayOutcome.succeeded(parsed.refundId());
            case "FAILED" -> RefundGatewayOutcome.failed(parsed.refundId(), "FAILED");
            default -> RefundGatewayOutcome.transientError();
        };
    }

    RefundStatusOutcome parseRefundGet(int statusCode, byte[] body) {
        if (statusCode == 404) {
            return new RefundStatusOutcome(RefundStatusOutcome.Kind.NOT_FOUND, null, "NOT_REFUNDED");
        }
        if (statusCode != 200) {
            return new RefundStatusOutcome(RefundStatusOutcome.Kind.TRANSIENT_ERROR, null, null);
        }
        ParsedRefund parsed = parseRefundJson(body);
        if (parsed == null) {
            return new RefundStatusOutcome(RefundStatusOutcome.Kind.TRANSIENT_ERROR, null, null);
        }
        return switch (parsed.status()) {
            case "SUCCEEDED" -> new RefundStatusOutcome(RefundStatusOutcome.Kind.SUCCEEDED, parsed.refundId(), null);
            case "FAILED" -> new RefundStatusOutcome(RefundStatusOutcome.Kind.FAILED, parsed.refundId(), "FAILED");
            default -> new RefundStatusOutcome(RefundStatusOutcome.Kind.TRANSIENT_ERROR, null, null);
        };
    }

    private record ParsedCharge(String chargeId, String status, String declineSuffix) {
    }

    private record ParsedRefund(String refundId, String status) {
    }

    private ParsedCharge parseChargeJson(byte[] body) {
        JsonNode root = readObject(body);
        if (root == null) {
            return null;
        }
        String chargeId = readBoundedText(root, "chargeId");
        String status = readBoundedText(root, "status");
        if (chargeId == null || status == null) {
            return null;
        }
        JsonNode declineNode = root.get("declineCode");
        String declineSuffix = "";
        if (declineNode != null && !declineNode.isNull()) {
            if (declineNode.getNodeType() != JsonNodeType.STRING) {
                return null;
            }
            String raw = declineNode.asString();
            String trimmed = raw.trim();
            if (raw.length() > MAX_FIELD_LEN || trimmed.length() > MAX_FIELD_LEN) {
                return null;
            }
            declineSuffix = trimmed;
        }
        return new ParsedCharge(chargeId, status, declineSuffix);
    }

    private ParsedRefund parseRefundJson(byte[] body) {
        JsonNode root = readObject(body);
        if (root == null) {
            return null;
        }
        String refundId = readBoundedText(root, "refundId");
        String status = readBoundedText(root, "status");
        if (refundId == null || status == null) {
            return null;
        }
        return new ParsedRefund(refundId, status);
    }

    private JsonNode readObject(byte[] body) {
        if (body == null || body.length == 0) {
            return null;
        }
        try {
            JsonNode node = json.readTree(body);
            return node != null && node.isObject() ? node : null;
        } catch (JacksonException ex) {
            return null;
        }
    }

    private static String readBoundedText(JsonNode obj, String field) {
        JsonNode node = obj.get(field);
        if (node == null || node.getNodeType() != JsonNodeType.STRING) {
            return null;
        }
        String trimmed = node.asString().trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_FIELD_LEN) {
            return null;
        }
        return trimmed;
    }
}
