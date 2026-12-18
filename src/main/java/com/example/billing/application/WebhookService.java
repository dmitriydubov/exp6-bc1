package com.example.billing.application;

import com.example.billing.application.WebhookPayloadParser.ParsedWebhookEvent;

/**
 * Verifies raw webhook signature, validates payload, and applies idempotent state changes.
 */
public class WebhookService {

    private final WebhookSignatureVerifier verifier;
    private final WebhookPayloadParser parser;
    private final WebhookTransactionSteps steps;

    public WebhookService(
            WebhookSignatureVerifier verifier,
            WebhookPayloadParser parser,
            WebhookTransactionSteps steps
    ) {
        this.verifier = verifier;
        this.parser = parser;
        this.steps = steps;
    }

    public WebhookAck process(String signatureHeader, byte[] rawBody) {
        byte[] body = rawBody == null ? new byte[0] : rawBody;
        verifier.verify(signatureHeader, body);
        ParsedWebhookEvent parsed = parser.parse(body);
        return steps.apply(parsed);
    }
}
