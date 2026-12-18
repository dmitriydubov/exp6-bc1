package com.example.billing.application;

import com.example.billing.domain.Refund;

public record RefundWriteResult(
        Refund refund,
        boolean replayed
) {
}
