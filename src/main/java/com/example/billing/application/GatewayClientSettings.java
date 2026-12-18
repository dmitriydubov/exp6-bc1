package com.example.billing.application;

import java.time.Duration;

public record GatewayClientSettings(
        int maxAttempts,
        Duration initialBackoff,
        String currency
) {
}
