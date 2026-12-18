package com.example.billing.application;

import com.example.billing.domain.Money;
import java.math.BigDecimal;

/**
 * Validates refund monetary strings with bounded cost before scaling.
 */
public final class RefundAmountValidator {

    private static final int MAX_AMOUNT_LENGTH = 64;
    private static final int MAX_INTEGER_DIGITS = 12;
    private static final int MAX_RAW_SCALE = 66;

    private RefundAmountValidator() {
    }

    public static Money requireRefundAmount(String raw, String field) {
        String trimmed = InputValidator.requireBounded(raw, MAX_AMOUNT_LENGTH, field);
        final BigDecimal parsed;
        try {
            parsed = new BigDecimal(trimmed);
        } catch (NumberFormatException ex) {
            throw BillingException.invalid(field, ex);
        }
        if (parsed.signum() <= 0) {
            throw BillingException.invalid(field);
        }
        if (parsed.precision() - parsed.scale() > MAX_INTEGER_DIGITS || parsed.scale() > MAX_RAW_SCALE) {
            throw BillingException.invalid(field);
        }
        try {
            return Money.parse(trimmed);
        } catch (IllegalArgumentException ex) {
            throw BillingException.invalid(field, ex);
        }
    }
}
