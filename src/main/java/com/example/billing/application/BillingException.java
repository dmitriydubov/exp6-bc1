package com.example.billing.application;

/**
 * Domain or input refusal mapped to a structured HTTP error response.
 */
public final class BillingException extends RuntimeException {

    public enum Kind {
        INVALID,
        UNAUTHORIZED,
        NOT_FOUND,
        CONFLICT,
        UNPROCESSABLE
    }

    private final Kind kind;
    private final String code;
    private final String detail;

    private BillingException(Kind kind, String code, String detail, Throwable cause) {
        super(code + ": " + detail, cause);
        this.kind = kind;
        this.code = code;
        this.detail = detail;
    }

    public static BillingException invalid(String field) {
        return new BillingException(Kind.INVALID, "VALIDATION", field, null);
    }

    public static BillingException invalid(String field, Throwable cause) {
        return new BillingException(Kind.INVALID, "VALIDATION", field, cause);
    }

    public static BillingException unauthorized(String code, String detail) {
        return new BillingException(Kind.UNAUTHORIZED, code, detail, null);
    }

    public static BillingException notFound(String detail) {
        return new BillingException(Kind.NOT_FOUND, "NOT_FOUND", detail, null);
    }

    public static BillingException conflict(String code, String detail) {
        return new BillingException(Kind.CONFLICT, code, detail, null);
    }

    public static BillingException conflict(String code, String detail, Throwable cause) {
        return new BillingException(Kind.CONFLICT, code, detail, cause);
    }

    public static BillingException unprocessable(String code, String detail) {
        return new BillingException(Kind.UNPROCESSABLE, code, detail, null);
    }

    public Kind kind() {
        return kind;
    }

    public String code() {
        return code;
    }

    public String detail() {
        return detail;
    }
}
