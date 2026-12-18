package com.example.billing.adapter.web;

public record ReconcileResultView(
        int checked,
        int succeeded,
        int failed,
        int stillPending
) {
}
