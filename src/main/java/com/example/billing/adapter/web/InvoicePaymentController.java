package com.example.billing.adapter.web;

import com.example.billing.application.PaymentService;
import com.example.billing.application.PaymentWriteResult;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP endpoints for initiating and listing payments of an invoice.
 */
@RestController
@RequestMapping("/api/invoices/{invoiceId}/payments")
public class InvoicePaymentController {

    private final PaymentService payments;

    public InvoicePaymentController(PaymentService payments) {
        this.payments = payments;
    }

    @PostMapping
    public ResponseEntity<PaymentView> create(
            @PathVariable("invoiceId") String invoiceId,
            @RequestBody CreatePaymentRequest request
    ) {
        PaymentWriteResult result = payments.pay(invoiceId, request.idempotencyKey());
        HttpStatus status = PaymentViewMapper.resolvePaymentStatus(result);
        return ResponseEntity.status(status)
                .body(PaymentViewMapper.toPaymentView(result.payment(), result.replayed()));
    }

    @GetMapping
    public List<PaymentView> list(@PathVariable("invoiceId") String invoiceId) {
        return payments.listByInvoice(invoiceId).stream()
                .map(p -> PaymentViewMapper.toPaymentView(p, false))
                .toList();
    }
}
