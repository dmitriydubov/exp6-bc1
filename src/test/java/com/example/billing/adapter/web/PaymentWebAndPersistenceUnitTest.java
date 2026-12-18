package com.example.billing.adapter.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.billing.adapter.persistence.JdbcInvoiceRepository;
import com.example.billing.adapter.persistence.JdbcOutboxEventRepository;
import com.example.billing.adapter.persistence.JdbcPaymentGatewayEventRepository;
import com.example.billing.adapter.persistence.JdbcPaymentRepository;
import com.example.billing.adapter.persistence.JdbcRefundRepository;
import com.example.billing.adapter.scheduling.OutboxPublishScheduler;
import com.example.billing.adapter.scheduling.PaymentReconciliationScheduler;
import com.example.billing.adapter.web.ApiViews.ErrorView;
import com.example.billing.application.BillingException;
import com.example.billing.application.PaymentGatewayPort.ChargeGatewayOutcome;
import com.example.billing.application.PaymentTestFixture;
import com.example.billing.application.PaymentTestFixture.SeededInvoice;
import com.example.billing.domain.InvoiceStatus;
import com.example.billing.domain.Money;
import com.example.billing.domain.OutboxEvent;
import com.example.billing.domain.Payment;
import com.example.billing.domain.PaymentGatewayEvent;
import com.example.billing.domain.PaymentStatus;
import com.example.billing.domain.Refund;
import com.example.billing.domain.RefundStatus;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class PaymentWebAndPersistenceUnitTest {

    @Test
    @Tag("risk-infra-errors")
    @Tag("risk-contract")
    @DisplayName("AC-42: Controllers, schedulers, and ApiExceptionHandler map 401 and transient DB 409 errors")
    void ac42ControllersSchedulersAndTransientDbErrorMapping() {
        PaymentTestFixture fx = new PaymentTestFixture();
        SeededInvoice seeded = fx.seedStandardInvoice();

        InvoicePaymentController invPayCtrl = new InvoicePaymentController(fx.paymentService);
        PaymentController payCtrl = new PaymentController(fx.paymentService, fx.reconciliationService);
        RefundController refCtrl = new RefundController(fx.refundService);
        PaymentWebhookController whCtrl = new PaymentWebhookController(fx.webhookService);

        ResponseEntity<PaymentView> created = invPayCtrl.create(
                seeded.invoice().id(), new CreatePaymentRequest("pay-1"));
        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        assertFalse(created.getBody().replayed());
        String payId = created.getBody().id();

        ResponseEntity<PaymentView> replay = invPayCtrl.create(
                seeded.invoice().id(), new CreatePaymentRequest("pay-1"));
        assertEquals(HttpStatus.OK, replay.getStatusCode());
        assertTrue(replay.getBody().replayed());

        assertEquals(1, invPayCtrl.list(seeded.invoice().id()).size());
        assertEquals(payId, payCtrl.get(payId).id());
        assertEquals(0, payCtrl.reconcile().checked());

        ResponseEntity<RefundView> refResp = refCtrl.create(payId, new CreateRefundRequest("ref-1", "10.00"));
        assertEquals(HttpStatus.CREATED, refResp.getStatusCode());
        assertEquals(1, refCtrl.list(payId).size());

        byte[] whBody = ("{\"eventId\":\"evt_ctrl\",\"type\":\"charge.succeeded\",\"chargeId\":\"ch_1\","
                + "\"merchantReference\":\"" + payId + "\",\"occurredAt\":\"2027-03-10T11:59:00Z\"}")
                .getBytes(StandardCharsets.UTF_8);
        String sig = PaymentTestFixture.signWebhook(PaymentTestFixture.DEFAULT_SECRET, 1804680000L, whBody);
        assertEquals("ALREADY_FINAL", whCtrl.receive(sig, whBody).outcome());

        fx.enqueueCharges(ChargeGatewayOutcome.pending("ch_pend"));
        String acc2 = fx.base.accountService.create(
                new com.example.billing.application.CreateAccountCommand("org-2", "Org 2")).id();
        String inv2 = fx.base.subscriptionService.create(
                new com.example.billing.application.CreateSubscriptionCommand(acc2, "PAY_M", 1, "2027-03-01"))
                .initialInvoice().id();
        ResponseEntity<PaymentView> accepted = invPayCtrl.create(inv2, new CreatePaymentRequest("pay-p"));
        assertEquals(HttpStatus.ACCEPTED, accepted.getStatusCode());

        new PaymentReconciliationScheduler(fx.reconciliationService).reconcile();
        new OutboxPublishScheduler(fx.outboxPublishService).publish();
        assertEquals(2, fx.publishedEvents.size());

        ApiExceptionHandler handler = new ApiExceptionHandler();
        ResponseEntity<ErrorView> unauth = handler.handleBilling(
                BillingException.unauthorized("INVALID_SIGNATURE", "Gateway-Signature"));
        assertEquals(HttpStatus.UNAUTHORIZED, unauth.getStatusCode());
        assertEquals("INVALID_SIGNATURE", unauth.getBody().error());

        ResponseEntity<ErrorView> lockErr = handler.handleTransientDb(new CannotAcquireLockException("locked"));
        assertEquals(HttpStatus.CONFLICT, lockErr.getStatusCode());
        assertEquals("CONCURRENT_MODIFICATION", lockErr.getBody().error());
        assertEquals("transaction", lockErr.getBody().detail());

        ResponseEntity<ErrorView> timeoutErr = handler.handleTransientDb(new QueryTimeoutException("timeout"));
        assertEquals(HttpStatus.CONFLICT, timeoutErr.getStatusCode());
        assertEquals("CONCURRENT_MODIFICATION", timeoutErr.getBody().error());
        assertEquals("transaction", timeoutErr.getBody().detail());
    }

    @Test
    @Tag("risk-order")
    @Tag("risk-storage")
    @DisplayName("Fast H2 Flyway JDBC repository transitions, seq ordering, and duplicate-key handling")
    void exercisesJdbcRepositoriesWithFlywayOnInMemoryH2() {
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:unit_" + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
                "sa",
                ""
        );
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();

        JdbcClient jdbc = JdbcClient.create(ds);
        Instant t0 = PaymentTestFixture.T0;
        jdbc.sql("INSERT INTO plans VALUES ('P1','Plan','GROWTH','MONTHLY',50.00,100,0.10,TRUE)").update();
        jdbc.sql("INSERT INTO accounts VALUES ('a1','ext-1','Acc','ACTIVE', TIMESTAMP '2027-03-10 12:00:00+00')").update();
        jdbc.sql("INSERT INTO subscriptions VALUES ('s1','a1','P1',1,'ACTIVE',DATE '2027-03-01',DATE '2027-04-01',TIMESTAMP '2027-03-10 12:00:00+00',1)").update();
        jdbc.sql("INSERT INTO invoices VALUES ('i1','s1','a1','RECURRING',DATE '2027-03-01',DATE '2027-04-01',50.00,50.00,'OPEN',TIMESTAMP '2027-03-10 12:00:00+00',NULL)").update();

        JdbcInvoiceRepository invRepo = new JdbcInvoiceRepository(jdbc);
        JdbcPaymentRepository payRepo = new JdbcPaymentRepository(jdbc);
        JdbcRefundRepository refRepo = new JdbcRefundRepository(jdbc);
        JdbcOutboxEventRepository obRepo = new JdbcOutboxEventRepository(jdbc);
        JdbcPaymentGatewayEventRepository gwRepo = new JdbcPaymentGatewayEventRepository(jdbc);

        assertTrue(invRepo.findByIdForUpdate("i1").isPresent());
        Payment p1 = new Payment("p1", "i1", "a1", "k1", Money.parse("50.00"), Money.ZERO,
                PaymentStatus.PENDING, null, null, 0, t0, t0);
        Payment p2 = new Payment("p2", "i1", "a1", "k2", Money.parse("50.00"), Money.ZERO,
                PaymentStatus.PENDING, null, null, 0, t0, t0);
        assertTrue(payRepo.insertIfAbsent(p1));
        assertFalse(payRepo.insertIfAbsent(p1));
        assertTrue(payRepo.completeFailedFromPending("p1", "ch_f", "DECLINED:x", 1, t0));
        assertFalse(payRepo.completeSucceededFromPending("p1", "ch_ok", 1, t0));

        assertTrue(payRepo.insertIfAbsent(p2));
        assertEquals("p2", payRepo.findPendingByInvoiceId("i1").orElseThrow().id());
        assertEquals(1, payRepo.findStuckPending(t0, 10).size());
        assertTrue(payRepo.updatePendingAfterAttempt("p2", "ch_p", 2, t0));
        assertTrue(payRepo.completeSucceededFromPending("p2", "ch_ok", null, t0));
        assertEquals(List.of("p1", "p2"), payRepo.findByInvoiceId("i1").stream().map(Payment::id).toList());

        assertTrue(invRepo.updateStatusIfOpen("i1", InvoiceStatus.PAID, t0));
        assertFalse(invRepo.updateStatusIfOpen("i1", InvoiceStatus.VOID, null));

        Refund r1 = new Refund("r1", "p2", "rk1", Money.parse("20.00"), RefundStatus.PENDING, null, null, t0, t0);
        Refund r2 = new Refund("r2", "p2", "rk2", Money.parse("15.00"), RefundStatus.PENDING, null, null, t0, t0);
        assertTrue(refRepo.insertIfAbsent(r1));
        assertFalse(refRepo.insertIfAbsent(r1));
        assertTrue(refRepo.insertIfAbsent(r2));
        assertEquals(Money.parse("35.00"), refRepo.sumPendingByPayment("p2"));
        assertTrue(refRepo.completeSucceededFromPending("r1", "re_1", t0));
        assertFalse(refRepo.completeFailedFromPending("r1", "re_f", "FAILED", t0));
        assertTrue(refRepo.completeFailedFromPending("r2", null, "NOT_REFUNDED", t0));
        assertEquals(List.of("r1", "r2"), refRepo.findByPaymentId("p2").stream().map(Refund::id).toList());
        payRepo.updateRefunded("p2", Money.parse("20.00"), PaymentStatus.PARTIALLY_REFUNDED, t0);
        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, payRepo.findByIdForUpdate("p2").orElseThrow().status());

        obRepo.insert(OutboxEvent.unpublished("ob1", "INVOICE", "i1", "INVOICE_PAID", "{}", t0));
        obRepo.insert(OutboxEvent.unpublished("ob2", "PAYMENT", "p1", "PAYMENT_FAILED", "{}", t0));
        List<OutboxEvent> unpub = obRepo.findUnpublished(10);
        assertEquals(List.of("ob1", "ob2"), unpub.stream().map(OutboxEvent::id).toList());
        assertNull(unpub.get(0).publishedAt());
        assertTrue(obRepo.markPublished("ob1", t0));
        assertFalse(obRepo.markPublished("ob1", t0));

        PaymentGatewayEvent ge = new PaymentGatewayEvent("ev1", "charge.succeeded", "p2", "ch_ok", t0, t0);
        assertTrue(gwRepo.insertIfAbsent(ge));
        assertFalse(gwRepo.insertIfAbsent(ge));
    }
}
