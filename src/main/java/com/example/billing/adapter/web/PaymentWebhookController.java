package com.example.billing.adapter.web;

import com.example.billing.application.WebhookService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP endpoint for receiving signed webhook notifications from the external payment gateway.
 */
@RestController
@RequestMapping("/api/payment-gateway/webhooks")
public class PaymentWebhookController {

    private static final String SIGNATURE_HEADER = "Gateway-Signature";

    private final WebhookService webhooks;

    public PaymentWebhookController(WebhookService webhooks) {
        this.webhooks = webhooks;
    }

    @PostMapping
    public WebhookAckView receive(
            @RequestHeader(value = SIGNATURE_HEADER, required = false) String signature,
            @RequestBody(required = false) byte[] rawBody
    ) {
        byte[] body = rawBody == null ? new byte[0] : rawBody;
        return PaymentViewMapper.toWebhookAckView(webhooks.process(signature, body));
    }
}
