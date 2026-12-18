package com.example.billing.application;

import java.time.Duration;

public record ReconciliationSettings(
        Duration stuckAfter
) {
}
