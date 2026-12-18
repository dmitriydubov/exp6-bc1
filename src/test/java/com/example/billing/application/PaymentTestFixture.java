package com.example.billing.application;

import com.example.billing.adapter.web.JacksonWebhookPayloadParser;
import com.example.billing.domain.Account;
import com.example.billing.domain.Invoice;
import com.example.billing.domain.Money;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.PaymentGatewayEvent;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * In-memory test harness for payment, refund, webhook, reconciliation, and outbox services.
 */
public final class PaymentTestFixture {

    public static final String DEFAULT_SECRET = "local-dev-secret";
    public static final Instant T0 = Instant.parse("2027-03-10T12:00:00Z");

    public final BillingTestFixture base = new BillingTestFixture();
    public final List<Duration> recordedSleeps = new ArrayList<>();
    public final List<PaymentGatewayPort.ChargeGatewayRequest> chargeCalls = new ArrayList<>();
    public final List<PaymentGatewayPort.RefundGatewayRequest> refundCalls = new ArrayList<>();
    public final List<String> chargeStatusCalls = new ArrayList<>();
    public final List<String> refundStatusCalls = new ArrayList<>();
    public final List<OutboxEvent> publishedEvents = new ArrayList<>();

    private final Deque<PaymentGatewayPort.ChargeGatewayOutcome> chargeQueue = new ArrayDeque<>();
    private final Deque<PaymentGatewayPort.RefundGatewayOutcome> refundQueue = new ArrayDeque<>();
    private final Map<String, PaymentGatewayPort.ChargeStatusOutcome> chargeStatuses = new LinkedHashMap<>();
    private final Map<String, PaymentGatewayPort.RefundStatusOutcome> refundStatuses = new LinkedHashMap<>();
    private PaymentGatewayPort.ChargeGatewayOutcome defaultCharge =
            PaymentGatewayPort.ChargeGatewayOutcome.succeeded("ch_1");
    private PaymentGatewayPort.RefundGatewayOutcome defaultRefund =
            PaymentGatewayPort.RefundGatewayOutcome.succeeded("re_1");
    private boolean interruptOnSleep;
    private int failPublishOnCall = -1;
    private int publishCallCounter;
    private boolean forceRefundTransitionClosed;

    private final AtomicLong refundSeq = new AtomicLong(1);
    private final AtomicLong outboxSeq = new AtomicLong(1);
    private final Map<String, RefundEntry> refundMap = new LinkedHashMap<>();
    private final Map<String, OutboxEvent> outboxMap = new LinkedHashMap<>();
    private final Map<String, PaymentGatewayEvent> gatewayEventMap = new LinkedHashMap<>();

    private record RefundEntry(long seq, Refund refund) {
    }

    public final BackoffSleeper sleeper = duration -> {
        recordedSleeps.add(duration);
        if (interruptOnSleep) {
            throw new InterruptedException("simulated sleep interrupt");
        }
    };

    public final OutboxEventPublisher publisher = event -> {
        publishCallCounter++;
        if (publishCallCounter == failPublishOnCall) {
            throw new IllegalStateException("simulated publish failure");
        }
        publishedEvents.add(event);
    };

    public final RefundRepository refunds = new RefundRepository() {
        @Override
        public Optional<Refund> findById(String id) {
            RefundEntry e = refundMap.get(id);
            return e == null ? Optional.empty() : Optional.of(e.refund());
        }

        @Override
        public Optional<Refund> findByPaymentAndIdempotencyKey(String paymentId, String idempotencyKey) {
            return refundMap.values().stream()
                    .map(RefundEntry::refund)
                    .filter(r -> r.paymentId().equals(paymentId) && r.idempotencyKey().equals(idempotencyKey))
                    .findFirst();
        }

        @Override
        public Money sumPendingByPayment(String paymentId) {
            Money sum = Money.ZERO;
            for (RefundEntry e : refundMap.values()) {
                if (e.refund().paymentId().equals(paymentId) && e.refund().status() == RefundStatus.PENDING) {
                    sum = sum.add(e.refund().amount());
                }
            }
            return sum;
        }

        @Override
        public List<Refund> findByPaymentId(String paymentId) {
            return refundMap.values().stream()
                    .filter(e -> e.refund().paymentId().equals(paymentId))
                    .sorted(Comparator.comparingLong(RefundEntry::seq))
                    .map(RefundEntry::refund)
                    .toList();
        }

        @Override
        public List<Refund> findStuckPending(Instant cutoffInclusive, int limit) {
            return refundMap.values().stream()
                    .filter(e -> e.refund().status() == RefundStatus.PENDING)
                    .filter(e -> !e.refund().createdAt().isAfter(cutoffInclusive))
                    .sorted(Comparator.comparingLong(RefundEntry::seq))
                    .limit(limit)
                    .map(RefundEntry::refund)
                    .toList();
        }

        @Override
        public boolean insertIfAbsent(Refund r) {
            if (refundMap.containsKey(r.id())
                    || findByPaymentAndIdempotencyKey(r.paymentId(), r.idempotencyKey()).isPresent()) {
                return false;
            }
            refundMap.put(r.id(), new RefundEntry(refundSeq.getAndIncrement(), r));
            return true;
        }

        @Override
        public boolean completeSucceededFromPending(String id, String gatewayRefundId, Instant updatedAt) {
            if (forceRefundTransitionClosed) {
                return false;
            }
            RefundEntry cur = refundMap.get(id);
            if (cur == null || cur.refund().status() != RefundStatus.PENDING) {
                return false;
            }
            Refund r = cur.refund();
            refundMap.put(id, new RefundEntry(cur.seq(), new Refund(
                    r.id(), r.paymentId(), r.idempotencyKey(), r.amount(),
                    RefundStatus.SUCCEEDED, gatewayRefundId, r.failureReason(), r.createdAt(), updatedAt)));
            return true;
        }

        @Override
        public boolean completeFailedFromPending(
                String id, String gatewayRefundId, String failureReason, Instant updatedAt
        ) {
            if (forceRefundTransitionClosed) {
                return false;
            }
            RefundEntry cur = refundMap.get(id);
            if (cur == null || cur.refund().status() != RefundStatus.PENDING) {
                return false;
            }
            Refund r = cur.refund();
            String gwId = gatewayRefundId != null ? gatewayRefundId : r.gatewayRefundId();
            refundMap.put(id, new RefundEntry(cur.seq(), new Refund(
                    r.id(), r.paymentId(), r.idempotencyKey(), r.amount(),
                    RefundStatus.FAILED, gwId, failureReason, r.createdAt(), updatedAt)));
            return true;
        }
    };

    public final OutboxEventRepository outbox = new OutboxEventRepository() {
        @Override
        public void insert(OutboxEvent event) {
            long seq = outboxSeq.getAndIncrement();
            outboxMap.put(event.id(), new OutboxEvent(
                    event.id(), seq, event.aggregateType(), event.aggregateId(),
                    event.eventType(), event.payload(), event.createdAt(), event.publishedAt()));
        }

        @Override
        public List<OutboxEvent> findUnpublished(int limit) {
            return outboxMap.values().stream()
                    .filter(e -> e.publishedAt() == null)
                    .sorted(Comparator.comparingLong(OutboxEvent::seq))
                    .limit(limit)
                    .toList();
        }

        @Override
        public boolean markPublished(String id, Instant publishedAt) {
            OutboxEvent cur = outboxMap.get(id);
            if (cur == null || cur.publishedAt() != null) {
                return false;
            }
            outboxMap.put(id, new OutboxEvent(
                    cur.id(), cur.seq(), cur.aggregateType(), cur.aggregateId(),
                    cur.eventType(), cur.payload(), cur.createdAt(), publishedAt));
            return true;
        }
    };

    public final PaymentGatewayEventRepository gatewayEvents = event ->
            gatewayEventMap.putIfAbsent(event.eventId(), event) == null;

    public final PaymentGatewayPort gateway = new PaymentGatewayPort() {
        @Override
        public ChargeGatewayOutcome charge(ChargeGatewayRequest request) {
            chargeCalls.add(request);
            return chargeQueue.isEmpty() ? defaultCharge : chargeQueue.removeFirst();
        }

        @Override
        public RefundGatewayOutcome refund(RefundGatewayRequest request) {
            refundCalls.add(request);
            return refundQueue.isEmpty() ? defaultRefund : refundQueue.removeFirst();
        }

        @Override
        public ChargeStatusOutcome getChargeStatus(String merchantReference) {
            chargeStatusCalls.add(merchantReference);
            return chargeStatuses.getOrDefault(merchantReference,
                    new ChargeStatusOutcome(ChargeStatusOutcome.Kind.TRANSIENT_ERROR, null, null));
        }

        @Override
        public RefundStatusOutcome getRefundStatus(String merchantReference) {
            refundStatusCalls.add(merchantReference);
            return refundStatuses.getOrDefault(merchantReference,
                    new RefundStatusOutcome(RefundStatusOutcome.Kind.TRANSIENT_ERROR, null, null));
        }
    };

    public final PaymentTransactionSteps paymentSteps = new PaymentTransactionSteps(
            base.invoices, base.payments, outbox, base.auditService, base.ids, base.clock);
    public final RefundTransactionSteps refundSteps = new RefundTransactionSteps(
            base.payments, refunds, outbox, base.auditService, base.ids, base.clock);
    public final WebhookTransactionSteps webhookSteps = new WebhookTransactionSteps(
            gatewayEvents, base.invoices, base.payments, paymentSteps, base.clock);

    public PaymentService paymentService = buildPaymentService(
            new GatewayClientSettings(3, Duration.ofMillis(200), "USD"));
    public RefundService refundService = buildRefundService(
            new GatewayClientSettings(3, Duration.ofMillis(200), "USD"));
    public WebhookService webhookService = buildWebhookService(
            new WebhookSettings(DEFAULT_SECRET, Duration.ofMinutes(5)));
    public PaymentReconciliationService reconciliationService = new PaymentReconciliationService(
            base.payments, refunds, gateway, paymentSteps, refundSteps,
            new ReconciliationSettings(Duration.ofMinutes(15)), base.clock);
    public OutboxPublishService outboxPublishService = new OutboxPublishService(outbox, publisher, base.clock);

    public PaymentService buildPaymentService(GatewayClientSettings settings) {
        return new PaymentService(paymentSteps, base.payments, base.invoices, gateway, sleeper, settings);
    }

    public RefundService buildRefundService(GatewayClientSettings settings) {
        return new RefundService(refundSteps, base.payments, refunds, gateway, sleeper, settings);
    }

    public WebhookService buildWebhookService(WebhookSettings settings) {
        return new WebhookService(
                new WebhookSignatureVerifier(settings, base.clock),
                new JacksonWebhookPayloadParser(),
                webhookSteps
        );
    }

    public record SeededInvoice(Account account, String subscriptionId, Invoice invoice) {
    }

    public SeededInvoice seedStandardInvoice() {
        base.planService.create(new CreatePlanCommand(
                "PAY_M", "Pay Monthly", "GROWTH", "MONTHLY", "60.25", 100L, "0.10"));
        Account account = base.accountService.create(new CreateAccountCommand("org-a", "Org A"));
        SubscriptionCreationResult sub = base.subscriptionService.create(
                new CreateSubscriptionCommand(account.id(), "PAY_M", 2, "2027-03-01"));
        return new SeededInvoice(account, sub.subscription().id(), sub.initialInvoice());
    }

    public void enqueueCharges(PaymentGatewayPort.ChargeGatewayOutcome... outcomes) {
        chargeQueue.addAll(List.of(outcomes));
    }

    public void setDefaultCharge(PaymentGatewayPort.ChargeGatewayOutcome outcome) {
        this.defaultCharge = outcome;
    }

    public void enqueueRefunds(PaymentGatewayPort.RefundGatewayOutcome... outcomes) {
        refundQueue.addAll(List.of(outcomes));
    }

    public void setDefaultRefund(PaymentGatewayPort.RefundGatewayOutcome outcome) {
        this.defaultRefund = outcome;
    }

    public void putChargeStatus(String merchantRef, PaymentGatewayPort.ChargeStatusOutcome outcome) {
        chargeStatuses.put(merchantRef, outcome);
    }

    public void putRefundStatus(String merchantRef, PaymentGatewayPort.RefundStatusOutcome outcome) {
        refundStatuses.put(merchantRef, outcome);
    }

    public void setInterruptOnSleep(boolean value) {
        this.interruptOnSleep = value;
    }

    public void setFailPublishOnCall(int callNumber) {
        this.failPublishOnCall = callNumber;
        this.publishCallCounter = 0;
    }

    public void setForceRefundTransitionClosed(boolean value) {
        this.forceRefundTransitionClosed = value;
    }

    public void putRefundDirect(Refund refund) {
        RefundEntry prev = refundMap.get(refund.id());
        long seq = prev != null ? prev.seq() : refundSeq.getAndIncrement();
        refundMap.put(refund.id(), new RefundEntry(seq, refund));
    }

    public List<OutboxEvent> allOutboxEvents() {
        return outboxMap.values().stream()
                .sorted(Comparator.comparingLong(OutboxEvent::seq))
                .toList();
    }

    public int gatewayEventCount() {
        return gatewayEventMap.size();
    }

    public static String signWebhook(String secret, long timestampSeconds, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update(Long.toString(timestampSeconds).getBytes(StandardCharsets.UTF_8));
            mac.update((byte) '.');
            byte[] digest = mac.doFinal(body);
            return "t=" + timestampSeconds + ",v1=" + HexFormat.of().formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}
