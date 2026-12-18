package com.example.billing.adapter.web;

import com.example.billing.application.RefundService;
import com.example.billing.application.RefundWriteResult;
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
 * HTTP endpoints for creating and listing partial refunds on a payment.
 */
@RestController
@RequestMapping("/api/payments/{paymentId}/refunds")
public class RefundController {

    private final RefundService refunds;

    public RefundController(RefundService refunds) {
        this.refunds = refunds;
    }

    @PostMapping
    public ResponseEntity<RefundView> create(
            @PathVariable("paymentId") String paymentId,
            @RequestBody CreateRefundRequest request
    ) {
        RefundWriteResult result = refunds.refund(paymentId, request.idempotencyKey(), request.amount());
        HttpStatus status = PaymentViewMapper.resolveRefundStatus(result);
        return ResponseEntity.status(status)
                .body(PaymentViewMapper.toRefundView(result.refund(), result.replayed()));
    }

    @GetMapping
    public List<RefundView> list(@PathVariable("paymentId") String paymentId) {
        return refunds.listByPayment(paymentId).stream()
                .map(r -> PaymentViewMapper.toRefundView(r, false))
                .toList();
    }
}
