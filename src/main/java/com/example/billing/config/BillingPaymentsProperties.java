package com.example.billing.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "billing.payments")
public record BillingPaymentsProperties(
        Duration stuckAfter,
        Duration reconcileInterval
) {
}
