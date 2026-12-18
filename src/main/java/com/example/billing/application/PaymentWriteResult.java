package com.example.billing.application;

import com.example.billing.domain.Payment;

public record PaymentWriteResult(
        Payment payment,
        boolean replayed
) {
}
