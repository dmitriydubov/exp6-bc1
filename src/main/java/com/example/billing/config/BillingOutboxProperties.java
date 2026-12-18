package com.example.billing.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "billing.outbox")
public record BillingOutboxProperties(
        Duration publishInterval
) {
}
