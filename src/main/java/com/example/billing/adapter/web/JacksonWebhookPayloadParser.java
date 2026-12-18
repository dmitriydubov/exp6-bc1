package com.example.billing.adapter.web;

import com.example.billing.application.BillingException;
import com.example.billing.application.InputValidator;
import com.example.billing.application.ScalarValidator;
import com.example.billing.application.WebhookPayloadParser;
import com.example.billing.application.WebhookTransactionSteps;
import java.time.Instant;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeType;

/**
 * Parses and validates raw JSON webhook payloads after cryptographic signature verification.
 */
public class JacksonWebhookPayloadParser implements WebhookPayloadParser {

    private static final int MAX_DECLINE_LENGTH = 200;

    private final JsonMapper json;

    public JacksonWebhookPayloadParser() {
        this(JsonMapper.builder().build());
    }

    public JacksonWebhookPayloadParser(JsonMapper json) {
        this.json = json;
    }

    @Override
    public ParsedWebhookEvent parse(byte[] rawBody) {
        if (rawBody == null || rawBody.length == 0) {
            throw BillingException.invalid("body");
        }
        final JsonNode root;
        try {
            root = json.readTree(rawBody);
        } catch (JacksonException ex) {
            throw BillingException.invalid("body", ex);
        }
        if (root == null || !root.isObject()) {
            throw BillingException.invalid("body");
        }
        String eventId = InputValidator.requireText(readNullableString(root, "eventId"), "eventId");
        String type = requireWebhookType(readNullableString(root, "type"));
        String chargeId = InputValidator.requireText(readNullableString(root, "chargeId"), "chargeId");
        String merchantReference = InputValidator.requireText(
                readNullableString(root, "merchantReference"), "merchantReference");
        Instant occurredAt = ScalarValidator.requireInstant(readNullableString(root, "occurredAt"), "occurredAt");
        String declineCode = parseDeclineCode(readNullableString(root, "declineCode"));
        return new ParsedWebhookEvent(eventId, type, chargeId, merchantReference, occurredAt, declineCode);
    }

    private static String readNullableString(JsonNode obj, String field) {
        JsonNode node = obj.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.getNodeType() != JsonNodeType.STRING) {
            throw BillingException.invalid(field);
        }
        return node.asString();
    }

    private static String requireWebhookType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw BillingException.invalid("type");
        }
        String trimmed = raw.trim();
        if (!WebhookTransactionSteps.TYPE_CHARGE_SUCCEEDED.equals(trimmed)
                && !WebhookTransactionSteps.TYPE_CHARGE_DECLINED.equals(trimmed)) {
            throw BillingException.invalid("type");
        }
        return trimmed;
    }

    private static String parseDeclineCode(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (raw.length() > MAX_DECLINE_LENGTH || trimmed.length() > MAX_DECLINE_LENGTH) {
            throw BillingException.invalid("declineCode");
        }
        return trimmed;
    }
}
