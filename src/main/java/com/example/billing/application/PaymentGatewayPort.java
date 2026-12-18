package com.example.billing.application;

import com.example.billing.domain.Money;

public interface PaymentGatewayPort {

    record ChargeGatewayRequest(
            String merchantReference,
            Money amount,
            String currency,
            String description
    ) {
    }

    record ChargeGatewayOutcome(Kind kind, String chargeId, String failureReason) {
        public enum Kind {
            SUCCEEDED,
            PENDING,
            FAILED,
            TRANSIENT_ERROR
        }

        public static ChargeGatewayOutcome succeeded(String chargeId) {
            return new ChargeGatewayOutcome(Kind.SUCCEEDED, chargeId, null);
        }

        public static ChargeGatewayOutcome pending(String chargeId) {
            return new ChargeGatewayOutcome(Kind.PENDING, chargeId, null);
        }

        public static ChargeGatewayOutcome failed(String chargeId, String failureReason) {
            return new ChargeGatewayOutcome(Kind.FAILED, chargeId, failureReason);
        }

        public static ChargeGatewayOutcome transientError() {
            return new ChargeGatewayOutcome(Kind.TRANSIENT_ERROR, null, null);
        }

        public boolean isTransient() {
            return kind == Kind.TRANSIENT_ERROR;
        }
    }

    record RefundGatewayRequest(
            String chargeId,
            String merchantReference,
            Money amount
    ) {
    }

    record RefundGatewayOutcome(Kind kind, String gatewayRefundId, String failureReason) {
        public enum Kind {
            SUCCEEDED,
            FAILED,
            TRANSIENT_ERROR
        }

        public static RefundGatewayOutcome succeeded(String gatewayRefundId) {
            return new RefundGatewayOutcome(Kind.SUCCEEDED, gatewayRefundId, null);
        }

        public static RefundGatewayOutcome failed(String gatewayRefundId, String failureReason) {
            return new RefundGatewayOutcome(Kind.FAILED, gatewayRefundId, failureReason);
        }

        public static RefundGatewayOutcome transientError() {
            return new RefundGatewayOutcome(Kind.TRANSIENT_ERROR, null, null);
        }

        public boolean isTransient() {
            return kind == Kind.TRANSIENT_ERROR;
        }
    }

    record ChargeStatusOutcome(Kind kind, String chargeId, String failureReason) {
        public enum Kind {
            SUCCEEDED,
            PENDING,
            FAILED,
            NOT_FOUND,
            TRANSIENT_ERROR
        }
    }

    record RefundStatusOutcome(Kind kind, String gatewayRefundId, String failureReason) {
        public enum Kind {
            SUCCEEDED,
            FAILED,
            NOT_FOUND,
            TRANSIENT_ERROR
        }
    }

    ChargeGatewayOutcome charge(ChargeGatewayRequest request);

    RefundGatewayOutcome refund(RefundGatewayRequest request);

    ChargeStatusOutcome getChargeStatus(String merchantReference);

    RefundStatusOutcome getRefundStatus(String merchantReference);
}
