package com.example.billing.config;

import com.example.billing.adapter.gateway.RestClientPaymentGateway;
import com.example.billing.adapter.outbox.LogOutboxEventPublisher;
import com.example.billing.adapter.persistence.JdbcOutboxEventRepository;
import com.example.billing.adapter.persistence.JdbcPaymentGatewayEventRepository;
import com.example.billing.adapter.persistence.JdbcPaymentRepository;
import com.example.billing.adapter.persistence.JdbcRefundRepository;
import com.example.billing.adapter.scheduling.OutboxPublishScheduler;
import com.example.billing.adapter.scheduling.PaymentReconciliationScheduler;
import com.example.billing.adapter.web.JacksonWebhookPayloadParser;
import com.example.billing.application.AuditService;
import com.example.billing.application.BackoffSleeper;
import com.example.billing.application.GatewayClientSettings;
import com.example.billing.application.IdGenerator;
import com.example.billing.application.InvoiceRepository;
import com.example.billing.application.OutboxEventPublisher;
import com.example.billing.application.OutboxEventRepository;
import com.example.billing.application.OutboxPublishService;
import com.example.billing.application.PaymentGatewayEventRepository;
import com.example.billing.application.PaymentGatewayPort;
import com.example.billing.application.PaymentReconciliationService;
import com.example.billing.application.PaymentRepository;
import com.example.billing.application.PaymentService;
import com.example.billing.application.PaymentTransactionSteps;
import com.example.billing.application.ReconciliationSettings;
import com.example.billing.application.RefundRepository;
import com.example.billing.application.RefundService;
import com.example.billing.application.RefundTransactionSteps;
import com.example.billing.application.WebhookPayloadParser;
import com.example.billing.application.WebhookService;
import com.example.billing.application.WebhookSettings;
import com.example.billing.application.WebhookSignatureVerifier;
import com.example.billing.application.WebhookTransactionSteps;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Wires payment gateway adapters, persistence ports, transactional steps, services, and schedulers.
 */
@Configuration
@EnableScheduling
@EnableConfigurationProperties({
        BillingGatewayProperties.class,
        BillingPaymentsProperties.class,
        BillingOutboxProperties.class
})
public class PaymentConfiguration {

    @Bean
    public PaymentRepository paymentRepository(JdbcClient jdbc) {
        return new JdbcPaymentRepository(jdbc);
    }

    @Bean
    public RefundRepository refundRepository(JdbcClient jdbc) {
        return new JdbcRefundRepository(jdbc);
    }

    @Bean
    public OutboxEventRepository outboxEventRepository(JdbcClient jdbc) {
        return new JdbcOutboxEventRepository(jdbc);
    }

    @Bean
    public PaymentGatewayEventRepository paymentGatewayEventRepository(JdbcClient jdbc) {
        return new JdbcPaymentGatewayEventRepository(jdbc);
    }

    @Bean
    @ConditionalOnMissingBean(PaymentGatewayPort.class)
    public PaymentGatewayPort paymentGatewayPort(BillingGatewayProperties props) {
        return new RestClientPaymentGateway(props.baseUrl(), props.connectTimeout(), props.readTimeout());
    }

    @Bean
    @ConditionalOnMissingBean(BackoffSleeper.class)
    public BackoffSleeper backoffSleeper() {
        return Thread::sleep;
    }

    @Bean
    @ConditionalOnMissingBean(OutboxEventPublisher.class)
    public OutboxEventPublisher outboxEventPublisher() {
        return new LogOutboxEventPublisher();
    }

    @Bean
    public WebhookPayloadParser webhookPayloadParser() {
        return new JacksonWebhookPayloadParser();
    }

    @Bean
    public WebhookSignatureVerifier webhookSignatureVerifier(BillingGatewayProperties props, Clock clock) {
        return new WebhookSignatureVerifier(
                new WebhookSettings(props.webhookSecret(), props.signatureTolerance()), clock);
    }

    @Bean
    public PaymentTransactionSteps paymentTransactionSteps(
            InvoiceRepository invoices,
            PaymentRepository payments,
            OutboxEventRepository outbox,
            AuditService auditService,
            IdGenerator ids,
            Clock clock
    ) {
        return new PaymentTransactionSteps(invoices, payments, outbox, auditService, ids, clock);
    }

    @Bean
    public RefundTransactionSteps refundTransactionSteps(
            PaymentRepository payments,
            RefundRepository refunds,
            OutboxEventRepository outbox,
            AuditService auditService,
            IdGenerator ids,
            Clock clock
    ) {
        return new RefundTransactionSteps(payments, refunds, outbox, auditService, ids, clock);
    }

    @Bean
    public WebhookTransactionSteps webhookTransactionSteps(
            PaymentGatewayEventRepository gatewayEvents,
            InvoiceRepository invoices,
            PaymentRepository payments,
            PaymentTransactionSteps paymentSteps,
            Clock clock
    ) {
        return new WebhookTransactionSteps(gatewayEvents, invoices, payments, paymentSteps, clock);
    }

    @Bean
    public PaymentService paymentService(
            PaymentTransactionSteps steps,
            PaymentRepository payments,
            InvoiceRepository invoices,
            PaymentGatewayPort gateway,
            BackoffSleeper sleeper,
            BillingGatewayProperties props
    ) {
        GatewayClientSettings settings = new GatewayClientSettings(
                props.maxAttempts(), props.initialBackoff(), props.currency());
        return new PaymentService(steps, payments, invoices, gateway, sleeper, settings);
    }

    @Bean
    public RefundService refundService(
            RefundTransactionSteps steps,
            PaymentRepository payments,
            RefundRepository refunds,
            PaymentGatewayPort gateway,
            BackoffSleeper sleeper,
            BillingGatewayProperties props
    ) {
        GatewayClientSettings settings = new GatewayClientSettings(
                props.maxAttempts(), props.initialBackoff(), props.currency());
        return new RefundService(steps, payments, refunds, gateway, sleeper, settings);
    }

    @Bean
    public WebhookService webhookService(
            WebhookSignatureVerifier verifier,
            WebhookPayloadParser parser,
            WebhookTransactionSteps steps
    ) {
        return new WebhookService(verifier, parser, steps);
    }

    @Bean
    public PaymentReconciliationService paymentReconciliationService(
            PaymentRepository payments,
            RefundRepository refunds,
            PaymentGatewayPort gateway,
            PaymentTransactionSteps paymentSteps,
            RefundTransactionSteps refundSteps,
            BillingPaymentsProperties props,
            Clock clock
    ) {
        return new PaymentReconciliationService(
                payments, refunds, gateway, paymentSteps, refundSteps,
                new ReconciliationSettings(props.stuckAfter()), clock);
    }

    @Bean
    public OutboxPublishService outboxPublishService(
            OutboxEventRepository outbox,
            OutboxEventPublisher publisher,
            Clock clock
    ) {
        return new OutboxPublishService(outbox, publisher, clock);
    }

    @Bean
    public PaymentReconciliationScheduler paymentReconciliationScheduler(
            PaymentReconciliationService reconciliationService
    ) {
        return new PaymentReconciliationScheduler(reconciliationService);
    }

    @Bean
    public OutboxPublishScheduler outboxPublishScheduler(OutboxPublishService outboxPublishService) {
        return new OutboxPublishScheduler(outboxPublishService);
    }
}
