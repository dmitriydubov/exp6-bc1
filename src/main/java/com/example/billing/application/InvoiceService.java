package com.example.billing.application;

import com.example.billing.domain.Invoice;
import com.example.billing.domain.InvoiceCalculator;
import com.example.billing.domain.InvoiceDraft;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.Payment;
import com.example.billing.domain.Plan;
import com.example.billing.domain.Subscription;
import com.example.billing.domain.SubscriptionPolicy;
import com.example.billing.domain.SubscriptionStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.transaction.annotation.Transactional;

/**
 * Closes billing periods and settles or voids invoices.
 */
public class InvoiceService {

    private static final String ENTITY_INVOICE = "INVOICE";
    private static final String ENTITY_SUBSCRIPTION = "SUBSCRIPTION";

    private final InvoiceRepository invoices;
    private final PaymentRepository payments;
    private final SubscriptionRepository subscriptions;
    private final AccountService accounts;
    private final PlanService plans;
    private final UsageService usage;
    private final AuditService audit;
    private final IdGenerator ids;
    private final Clock clock;

    public InvoiceService(
            InvoiceRepository invoices,
            PaymentRepository payments,
            SubscriptionRepository subscriptions,
            AccountService accounts,
            PlanService plans,
            UsageService usage,
            AuditService audit,
            IdGenerator ids,
            Clock clock
    ) {
        this.invoices = invoices;
        this.payments = payments;
        this.subscriptions = subscriptions;
        this.accounts = accounts;
        this.plans = plans;
        this.usage = usage;
        this.audit = audit;
        this.ids = ids;
        this.clock = clock;
    }

    @Transactional
    public PeriodCloseResult closePeriod(String rawSubscriptionId) {
        Subscription current = loadActiveForClose(rawSubscriptionId);
        Plan plan = plans.getByCode(current.planCode());
        Instant now = clock.instant();
        long used = usage.sumUsedUnits(current.id(), current.periodStart(), current.periodEnd());
        Optional<Invoice> overage = issueOverageIfAny(current, plan, used, now);
        Subscription advanced = SubscriptionPolicy.advancePeriod(current, plan.cycle());
        if (!subscriptions.update(advanced, current.version())) {
            throw BillingException.conflict("CONCURRENT_MODIFICATION", current.id());
        }
        Invoice renewal = InvoiceCalculator.recurringInvoice(new InvoiceDraft(ids.nextId(), advanced, now), plan);
        invoices.insert(renewal);
        audit.append(ENTITY_SUBSCRIPTION, advanced.id(), "PERIOD_CLOSED", "nextPeriodStart=" + advanced.periodStart());
        audit.append(ENTITY_INVOICE, renewal.id(), "INVOICE_ISSUED", "kind=RECURRING,total=" + renewal.total());
        return new PeriodCloseResult(advanced, renewal, overage);
    }

    public Invoice getById(String rawId) {
        String id = InputValidator.requireKey(rawId, "invoiceId");
        return invoices.findById(id).orElseThrow(() -> BillingException.notFound(id));
    }

    public List<Invoice> listByAccount(String rawAccountId) {
        String accountId = accounts.getById(rawAccountId).id();
        return invoices.findByAccount(accountId);
    }

    @Transactional
    public Invoice pay(String rawInvoiceId) {
        Invoice current = requireOpenInvoice(rawInvoiceId);
        Instant now = clock.instant();
        Invoice paid = InvoiceCalculator.markPaid(current, now);
        if (!invoices.updateStatusIfOpen(paid.id(), InvoiceStatus.PAID, now)) {
            throw BillingException.conflict("CONCURRENT_MODIFICATION", paid.id());
        }
        audit.append(ENTITY_INVOICE, paid.id(), "INVOICE_PAID", "total=" + paid.total());
        return paid;
    }

    @Transactional
    public Invoice voidInvoice(String rawInvoiceId) {
        Invoice current = requireOpenInvoice(rawInvoiceId);
        Invoice voided = InvoiceCalculator.markVoid(current);
        if (!invoices.updateStatusIfOpen(voided.id(), InvoiceStatus.VOID, null)) {
            throw BillingException.conflict("CONCURRENT_MODIFICATION", voided.id());
        }
        audit.append(ENTITY_INVOICE, voided.id(), "INVOICE_VOIDED", "total=" + voided.total());
        return voided;
    }

    private Subscription loadActiveForClose(String rawSubscriptionId) {
        String id = InputValidator.requireKey(rawSubscriptionId, "subscriptionId");
        Subscription current = subscriptions.findById(id).orElseThrow(() -> BillingException.notFound(id));
        if (current.status() != SubscriptionStatus.ACTIVE) {
            throw BillingException.unprocessable("SUBSCRIPTION_NOT_ACTIVE", current.status().name());
        }
        LocalDate today = clock.instant().atOffset(ZoneOffset.UTC).toLocalDate();
        if (today.isBefore(current.periodEnd())) {
            throw BillingException.unprocessable("PERIOD_NOT_ENDED", current.periodEnd().toString());
        }
        return current;
    }

    private Optional<Invoice> issueOverageIfAny(Subscription current, Plan plan, long used, Instant now) {
        InvoiceDraft draft = new InvoiceDraft(ids.nextId(), current, now);
        Optional<Invoice> overage = InvoiceCalculator.overageInvoice(draft, plan, used);
        if (overage.isPresent()) {
            Invoice issued = overage.get();
            invoices.insert(issued);
            audit.append(ENTITY_INVOICE, issued.id(), "INVOICE_ISSUED", "kind=OVERAGE,total=" + issued.total());
        }
        return overage;
    }

    private Invoice requireOpenInvoice(String rawInvoiceId) {
        String id = InputValidator.requireKey(rawInvoiceId, "invoiceId");
        Invoice current = invoices.findByIdForUpdate(id).orElseThrow(() -> BillingException.notFound(id));
        if (current.status() != InvoiceStatus.OPEN) {
            throw BillingException.unprocessable("INVOICE_NOT_OPEN", current.status().name());
        }
        Optional<Payment> pending = payments.findPendingByInvoiceId(current.id());
        if (pending.isPresent()) {
            throw BillingException.conflict("PAYMENT_IN_PROGRESS", pending.get().id());
        }
        return current;
    }
}
