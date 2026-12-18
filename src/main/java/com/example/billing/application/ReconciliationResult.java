package com.example.billing.application;

public record ReconciliationResult(
        int checked,
        int succeeded,
        int failed,
        int stillPending
) {
}
