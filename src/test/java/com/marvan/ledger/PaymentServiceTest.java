package com.marvan.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.marvan.ledger.PaymentService.CreatePaymentRequest;
import com.marvan.ledger.PaymentService.CreateRefundRequest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PaymentServiceTest {

    private Ledger ledger;
    private List<String> events;
    private PaymentService service;

    @BeforeEach
    void setUp() {
        ledger = new Ledger();
        events = Collections.synchronizedList(new ArrayList<>());
        service = new PaymentService(ledger, (type, data) -> events.add(type));
    }

    private static CreatePaymentRequest pay(long amount) {
        return new CreatePaymentRequest("cus_1", "mer_1", amount, "USD");
    }

    @Test
    void paymentMovesMoneyAndLedgerBalances() {
        var p = service.createPayment("k1", pay(1000)).value();
        assertEquals("succeeded", p.status());
        assertEquals(-1000, service.customerBalance("cus_1", "USD"));
        assertEquals(1000, service.merchantBalance("mer_1", "USD"));
        assertTrue(service.ledgerBalanced());
    }

    @Test
    void duplicateKeyReturnsSamePaymentAndChargesOnce() {
        var first = service.createPayment("k1", pay(1000));
        var second = service.createPayment("k1", pay(1000));

        assertFalse(first.replayed());
        assertTrue(second.replayed());
        assertEquals(first.value().id(), second.value().id());
        assertEquals(1000, service.merchantBalance("mer_1", "USD"));
        assertEquals(List.of("payment.succeeded"), events, "webhook must fire once, not on replay");
    }

    @Test
    void sameKeyWithDifferentBodyIsRejected() {
        service.createPayment("k1", pay(1000));
        ApiException e = assertThrows(ApiException.class, () -> service.createPayment("k1", pay(2000)));
        assertEquals(409, e.status());
        assertEquals(1000, service.merchantBalance("mer_1", "USD"));
    }

    @Test
    void concurrentDuplicatesExecuteExactlyOnce() throws Exception {
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return service.createPayment("same-key", pay(500)).value().id();
            }));
        }
        start.countDown();
        List<String> ids = new ArrayList<>();
        for (Future<String> f : futures) ids.add(f.get(10, TimeUnit.SECONDS));
        pool.shutdown();

        assertEquals(1, ids.stream().distinct().count(), "all callers must see the same payment");
        assertEquals(500, service.merchantBalance("mer_1", "USD"), "merchant must be credited once");
        assertEquals(1, events.size());
    }

    @Test
    void missingOrOversizedKeyIsRejected() {
        assertEquals(400, assertThrows(ApiException.class, () -> service.createPayment(null, pay(1))).status());
        assertEquals(400, assertThrows(ApiException.class, () -> service.createPayment(" ", pay(1))).status());
        assertEquals(400, assertThrows(ApiException.class,
                () -> service.createPayment("x".repeat(256), pay(1))).status());
    }

    @Test
    void invalidPaymentsAreRejected() {
        assertEquals(400, assertThrows(ApiException.class,
                () -> service.createPayment("a", new CreatePaymentRequest("c", "m", 0, "USD"))).status());
        assertEquals(400, assertThrows(ApiException.class,
                () -> service.createPayment("b", new CreatePaymentRequest("c", "m", -5, "USD"))).status());
        assertEquals(400, assertThrows(ApiException.class,
                () -> service.createPayment("c", new CreatePaymentRequest("c", "m", 5, "usd"))).status());
        assertEquals(400, assertThrows(ApiException.class,
                () -> service.createPayment("d", new CreatePaymentRequest("same", "same", 5, "USD"))).status());
        assertTrue(service.ledgerBalanced());
    }

    @Test
    void partialAndFullRefundsReverseLedgerEntries() {
        var p = service.createPayment("p", pay(1000)).value();

        service.createRefund("r1", new CreateRefundRequest(p.id(), 400));
        assertEquals("partially_refunded", service.getPayment(p.id()).status());
        assertEquals(600, service.merchantBalance("mer_1", "USD"));
        assertEquals(-600, service.customerBalance("cus_1", "USD"));

        service.createRefund("r2", new CreateRefundRequest(p.id(), 600));
        assertEquals("refunded", service.getPayment(p.id()).status());
        assertEquals(0, service.merchantBalance("mer_1", "USD"));
        assertEquals(0, service.customerBalance("cus_1", "USD"));
        assertTrue(service.ledgerBalanced());
    }

    @Test
    void refundCannotExceedPayment() {
        var p = service.createPayment("p", pay(1000)).value();
        service.createRefund("r1", new CreateRefundRequest(p.id(), 700));

        ApiException e = assertThrows(ApiException.class,
                () -> service.createRefund("r2", new CreateRefundRequest(p.id(), 400)));
        assertEquals(422, e.status());
        assertEquals("refund_exceeds_payment", e.code());
        assertEquals(300, service.merchantBalance("mer_1", "USD"), "failed refund must not move money");
    }

    @Test
    void refundOfUnknownPaymentIs404() {
        ApiException e = assertThrows(ApiException.class,
                () -> service.createRefund("r1", new CreateRefundRequest("pay_nope", 10)));
        assertEquals(404, e.status());
    }

    @Test
    void duplicateRefundKeyRefundsOnce() {
        var p = service.createPayment("p", pay(1000)).value();
        var a = service.createRefund("r1", new CreateRefundRequest(p.id(), 300));
        var b = service.createRefund("r1", new CreateRefundRequest(p.id(), 300));
        assertTrue(b.replayed());
        assertEquals(a.value().id(), b.value().id());
        assertEquals(700, service.merchantBalance("mer_1", "USD"));
    }

    @Test
    void failedRefundReleasesItsKeySoCallerCanRetry() {
        var p = service.createPayment("p", pay(100)).value();
        assertThrows(ApiException.class, () -> service.createRefund("r1", new CreateRefundRequest(p.id(), 500)));
        // Same key, corrected request: must be allowed, not treated as a conflict.
        var ok = service.createRefund("r1", new CreateRefundRequest(p.id(), 50));
        assertFalse(ok.replayed());
    }

    @Test
    void concurrentRefundsNeverExceedPaymentAmount() throws Exception {
        var p = service.createPayment("p", pay(100)).value();
        int threads = 12;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            String key = "refund-" + i; // distinct keys: idempotency does not help, only the balance check does
            futures.add(pool.submit(() -> {
                start.await();
                try {
                    service.createRefund(key, new CreateRefundRequest(p.id(), 30));
                    return true;
                } catch (ApiException e) {
                    return false;
                }
            }));
        }
        start.countDown();
        long succeeded = 0;
        for (Future<Boolean> f : futures) if (f.get(10, TimeUnit.SECONDS)) succeeded++;
        pool.shutdown();

        assertEquals(3, succeeded, "100 / 30 allows exactly 3 refunds");
        assertEquals(10, service.merchantBalance("mer_1", "USD"));
        assertEquals(90, service.getPayment(p.id()).refunded());
        assertTrue(service.ledgerBalanced());
    }
}
