package com.example.billing.adapter.web;

import com.example.billing.application.PaymentReconciliationService;
import com.example.billing.application.PaymentService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP endpoints for reading individual payments and triggering stuck-payment reconciliation.
 */
@RestController
@RequestMapping("/api/payments")
public class PaymentController {

    private final PaymentService payments;
    private final PaymentReconciliationService reconciliation;

    public PaymentController(PaymentService payments, PaymentReconciliationService reconciliation) {
        this.payments = payments;
        this.reconciliation = reconciliation;
    }

    @GetMapping("/{paymentId}")
    public PaymentView get(@PathVariable("paymentId") String paymentId) {
        return PaymentViewMapper.toPaymentView(payments.getById(paymentId), false);
    }

    @PostMapping("/reconcile")
    public ReconcileResultView reconcile() {
        return PaymentViewMapper.toReconcileView(reconciliation.reconcile());
    }
}
