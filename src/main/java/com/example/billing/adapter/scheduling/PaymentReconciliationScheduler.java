package com.example.billing.adapter.scheduling;

import com.example.billing.application.PaymentReconciliationService;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Periodic background trigger for reconciling stuck pending payments and refunds.
 */
public class PaymentReconciliationScheduler {

    private final PaymentReconciliationService reconciliationService;

    public PaymentReconciliationScheduler(PaymentReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @Scheduled(
            fixedDelayString = "${billing.payments.reconcile-interval}",
            initialDelayString = "${billing.payments.reconcile-interval}"
    )
    public void reconcile() {
        reconciliationService.reconcile();
    }
}
