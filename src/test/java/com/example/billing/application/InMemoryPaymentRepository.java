package com.example.billing.application;

import com.example.billing.domain.Money;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentStatus;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-memory {@link PaymentRepository} with deterministic sequence ordering and race simulation hooks.
 */
public final class InMemoryPaymentRepository implements PaymentRepository {

    private record Entry(long seq, Payment payment) {
    }

    private final AtomicLong seqGen = new AtomicLong(1);
    private final Map<String, Entry> byId = new LinkedHashMap<>();
    private boolean forceConditionalTransitionClosed;
    private boolean forceInsertRace;
    private Payment racedWinner;

    public void setForceConditionalTransitionClosed(boolean value) {
        this.forceConditionalTransitionClosed = value;
    }

    public void simulateInsertRace(Payment winner) {
        this.forceInsertRace = true;
        this.racedWinner = winner;
    }

    public void putDirect(Payment payment) {
        Entry prev = byId.get(payment.id());
        long seq = prev != null ? prev.seq() : seqGen.getAndIncrement();
        byId.put(payment.id(), new Entry(seq, payment));
    }

    @Override
    public Optional<Payment> findById(String id) {
        Entry e = byId.get(id);
        return e == null ? Optional.empty() : Optional.of(e.payment());
    }

    @Override
    public Optional<Payment> findByIdForUpdate(String id) {
        return findById(id);
    }

    @Override
    public Optional<Payment> findByInvoiceAndIdempotencyKey(String invoiceId, String idempotencyKey) {
        return byId.values().stream()
                .map(Entry::payment)
                .filter(p -> p.invoiceId().equals(invoiceId) && p.idempotencyKey().equals(idempotencyKey))
                .findFirst();
    }

    @Override
    public Optional<Payment> findPendingByInvoiceId(String invoiceId) {
        return byId.values().stream()
                .sorted(Comparator.comparingLong(Entry::seq))
                .map(Entry::payment)
                .filter(p -> p.invoiceId().equals(invoiceId) && p.status() == PaymentStatus.PENDING)
                .findFirst();
    }

    @Override
    public List<Payment> findByInvoiceId(String invoiceId) {
        return byId.values().stream()
                .filter(e -> e.payment().invoiceId().equals(invoiceId))
                .sorted(Comparator.comparingLong(Entry::seq))
                .map(Entry::payment)
                .toList();
    }

    @Override
    public List<Payment> findStuckPending(Instant cutoffInclusive, int limit) {
        return byId.values().stream()
                .filter(e -> e.payment().status() == PaymentStatus.PENDING)
                .filter(e -> !e.payment().createdAt().isAfter(cutoffInclusive))
                .sorted(Comparator.comparingLong(Entry::seq))
                .limit(limit)
                .map(Entry::payment)
                .toList();
    }

    @Override
    public boolean insertIfAbsent(Payment payment) {
        if (forceInsertRace) {
            forceInsertRace = false;
            if (racedWinner != null) {
                putDirect(racedWinner);
            }
            return false;
        }
        boolean duplicate = byId.containsKey(payment.id())
                || findByInvoiceAndIdempotencyKey(payment.invoiceId(), payment.idempotencyKey()).isPresent();
        if (duplicate) {
            return false;
        }
        byId.put(payment.id(), new Entry(seqGen.getAndIncrement(), payment));
        return true;
    }

    @Override
    public boolean completeSucceededFromPending(String id, String chargeId, Integer attempts, Instant updatedAt) {
        if (forceConditionalTransitionClosed) {
            return false;
        }
        Entry cur = byId.get(id);
        if (cur == null || cur.payment().status() != PaymentStatus.PENDING) {
            return false;
        }
        Payment p = cur.payment();
        int nextAttempts = attempts != null ? attempts : p.attempts();
        byId.put(id, new Entry(cur.seq(), new Payment(
                p.id(), p.invoiceId(), p.accountId(), p.idempotencyKey(), p.amount(), p.refundedAmount(),
                PaymentStatus.SUCCEEDED, chargeId, p.failureReason(), nextAttempts, p.createdAt(), updatedAt)));
        return true;
    }

    @Override
    public boolean completeFailedFromPending(
            String id, String chargeId, String failureReason, Integer attempts, Instant updatedAt
    ) {
        if (forceConditionalTransitionClosed) {
            return false;
        }
        Entry cur = byId.get(id);
        if (cur == null || cur.payment().status() != PaymentStatus.PENDING) {
            return false;
        }
        Payment p = cur.payment();
        String nextChargeId = chargeId != null ? chargeId : p.chargeId();
        int nextAttempts = attempts != null ? attempts : p.attempts();
        byId.put(id, new Entry(cur.seq(), new Payment(
                p.id(), p.invoiceId(), p.accountId(), p.idempotencyKey(), p.amount(), p.refundedAmount(),
                PaymentStatus.FAILED, nextChargeId, failureReason, nextAttempts, p.createdAt(), updatedAt)));
        return true;
    }

    @Override
    public boolean updatePendingAfterAttempt(String id, String chargeId, int attempts, Instant updatedAt) {
        if (forceConditionalTransitionClosed) {
            return false;
        }
        Entry cur = byId.get(id);
        if (cur == null || cur.payment().status() != PaymentStatus.PENDING) {
            return false;
        }
        Payment p = cur.payment();
        String nextChargeId = chargeId != null ? chargeId : p.chargeId();
        byId.put(id, new Entry(cur.seq(), new Payment(
                p.id(), p.invoiceId(), p.accountId(), p.idempotencyKey(), p.amount(), p.refundedAmount(),
                PaymentStatus.PENDING, nextChargeId, p.failureReason(), attempts, p.createdAt(), updatedAt)));
        return true;
    }

    @Override
    public void updateRefunded(String id, Money refundedAmount, PaymentStatus status, Instant updatedAt) {
        Entry cur = byId.get(id);
        if (cur != null) {
            Payment p = cur.payment();
            byId.put(id, new Entry(cur.seq(), new Payment(
                    p.id(), p.invoiceId(), p.accountId(), p.idempotencyKey(), p.amount(), refundedAmount,
                    status, p.chargeId(), p.failureReason(), p.attempts(), p.createdAt(), updatedAt)));
        }
    }
}
