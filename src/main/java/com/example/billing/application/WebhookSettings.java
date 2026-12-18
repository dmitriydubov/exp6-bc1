package com.example.billing.application;

import java.time.Duration;

public record WebhookSettings(
        String webhookSecret,
        Duration signatureTolerance
) {
    @Override
    public String toString() {
        return "WebhookSettings[webhookSecret=[REDACTED], signatureTolerance=" + signatureTolerance + "]";
    }
}
