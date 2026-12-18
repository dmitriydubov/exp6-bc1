package com.example.billing.adapter.web;

import com.example.billing.adapter.web.ApiViews.ErrorView;
import com.example.billing.application.BillingException;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Translates domain and request-binding failures into structured JSON error payloads.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(BillingException.class)
    public ResponseEntity<ErrorView> handleBilling(BillingException ex) {
        return ResponseEntity.status(mapStatus(ex.kind())).body(new ErrorView(ex.code(), ex.detail()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorView> handleUnreadable(HttpMessageNotReadableException ex) {
        return ResponseEntity.badRequest().body(new ErrorView("VALIDATION", "body"));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorView> handleMissingParam(MissingServletRequestParameterException ex) {
        return ResponseEntity.badRequest().body(new ErrorView("VALIDATION", ex.getParameterName()));
    }

    @ExceptionHandler({ConcurrencyFailureException.class, QueryTimeoutException.class})
    public ResponseEntity<ErrorView> handleTransientDb(TransientDataAccessException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ErrorView("CONCURRENT_MODIFICATION", "transaction"));
    }

    private static HttpStatus mapStatus(BillingException.Kind kind) {
        return switch (kind) {
            case INVALID -> HttpStatus.BAD_REQUEST;
            case UNAUTHORIZED -> HttpStatus.UNAUTHORIZED;
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case CONFLICT -> HttpStatus.CONFLICT;
            case UNPROCESSABLE -> HttpStatus.UNPROCESSABLE_CONTENT;
        };
    }
}
