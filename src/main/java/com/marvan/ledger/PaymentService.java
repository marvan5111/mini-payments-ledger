package com.marvan.ledger;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

public final class PaymentService {

    public record CreatePaymentRequest(String customerId, String merchantId, long amount, String currency) {}

    public record CreateRefundRequest(String paymentId, long amount) {}

    public record Payment(String id, String customerId, String merchantId, long amount, String currency,
                          long refunded, long created) {
        public String status() {
            if (refunded == 0) return "succeeded";
            return refunded == amount ? "refunded" : "partially_refunded";
        }

        Payment withRefunded(long newRefunded) {
            return new Payment(id, customerId, merchantId, amount, currency, newRefunded, created);
        }
    }

    public record Refund(String id, String paymentId, long amount, String currency, long created) {}

    private static final int MAX_KEY_LENGTH = 255;

    private final Ledger ledger;
    private final IdempotencyStore idempotency = new IdempotencyStore();
    private final Map<String, Payment> payments = new ConcurrentHashMap<>();
    private final BiConsumer<String, Object> eventListener;

    public PaymentService(Ledger ledger) {
        this(ledger, (type, data) -> {});
    }

    /** The listener is called once per newly created object (never on an idempotent replay). */
    public PaymentService(Ledger ledger, BiConsumer<String, Object> eventListener) {
        this.ledger = ledger;
        this.eventListener = eventListener;
    }

    public IdempotencyStore.Result<Payment> createPayment(String idempotencyKey, CreatePaymentRequest req) {
        requireKey(idempotencyKey);
        validate(req);
        String fp = IdempotencyStore.fingerprint(req.toString());

        IdempotencyStore.Result<Payment> result = idempotency.execute("payment", idempotencyKey, fp, () -> {
            String id = newId("pay");
            // One atomic ledger transaction: customer pays, merchant receives.
            ledger.post(id, req.currency(), List.of(
                    new Ledger.Leg(customerAccount(req.customerId()), -req.amount()),
                    new Ledger.Leg(merchantAccount(req.merchantId()), req.amount())));
            Payment p = new Payment(id, req.customerId(), req.merchantId(), req.amount(), req.currency(),
                    0L, Instant.now().getEpochSecond());
            payments.put(id, p);
            return p;
        });
        if (!result.replayed()) {
            eventListener.accept("payment.succeeded", result.value());
        }
        return result;
    }

    public IdempotencyStore.Result<Refund> createRefund(String idempotencyKey, CreateRefundRequest req) {
        requireKey(idempotencyKey);
        if (req == null || req.paymentId() == null || req.paymentId().isBlank()) {
            throw ApiException.badRequest("paymentId is required");
        }
        if (req.amount() <= 0) {
            throw ApiException.badRequest("amount must be a positive integer (minor units)");
        }
        String fp = IdempotencyStore.fingerprint(req.toString());

        IdempotencyStore.Result<Refund> result = idempotency.execute("refund", idempotencyKey, fp, () -> {
            AtomicReference<Refund> created = new AtomicReference<>();
            // compute() serialises all refunds on one payment, so two concurrent refunds can never
            // both pass the "remaining balance" check.
            Payment updated = payments.compute(req.paymentId(), (id, p) -> {
                if (p == null) {
                    throw ApiException.notFound("No such payment: " + req.paymentId());
                }
                long remaining = p.amount() - p.refunded();
                if (req.amount() > remaining) {
                    throw ApiException.unprocessable("refund_exceeds_payment",
                            "Refund of " + req.amount() + " exceeds refundable amount of " + remaining + ".");
                }
                String refundId = newId("re");
                ledger.post(refundId, p.currency(), List.of(
                        new Ledger.Leg(merchantAccount(p.merchantId()), -req.amount()),
                        new Ledger.Leg(customerAccount(p.customerId()), req.amount())));
                created.set(new Refund(refundId, p.id(), req.amount(), p.currency(),
                        Instant.now().getEpochSecond()));
                return p.withRefunded(p.refunded() + req.amount());
            });
            assert updated != null;
            return created.get();
        });
        if (!result.replayed()) {
            eventListener.accept("refund.created", result.value());
        }
        return result;
    }

    public Payment getPayment(String id) {
        Payment p = payments.get(id);
        if (p == null) {
            throw ApiException.notFound("No such payment: " + id);
        }
        return p;
    }

    public long customerBalance(String customerId, String currency) {
        return ledger.balance(customerAccount(customerId), currency);
    }

    public long merchantBalance(String merchantId, String currency) {
        return ledger.balance(merchantAccount(merchantId), currency);
    }

    public boolean ledgerBalanced() {
        return ledger.isBalanced();
    }

    private static void validate(CreatePaymentRequest req) {
        if (req == null) throw ApiException.badRequest("request body is required");
        if (isBlank(req.customerId())) throw ApiException.badRequest("customerId is required");
        if (isBlank(req.merchantId())) throw ApiException.badRequest("merchantId is required");
        if (req.customerId().equals(req.merchantId())) {
            throw ApiException.badRequest("customerId and merchantId must differ");
        }
        if (req.amount() <= 0) throw ApiException.badRequest("amount must be a positive integer (minor units)");
        if (req.currency() == null || !req.currency().matches("[A-Z]{3}")) {
            throw ApiException.badRequest("currency must be a 3-letter uppercase ISO code");
        }
    }

    private static void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw ApiException.badRequest("Idempotency-Key header is required");
        }
        if (key.length() > MAX_KEY_LENGTH) {
            throw ApiException.badRequest("Idempotency-Key must be at most " + MAX_KEY_LENGTH + " characters");
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String customerAccount(String id) {
        return "customer:" + id;
    }

    private static String merchantAccount(String id) {
        return "merchant:" + id;
    }

    private static String newId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }
}
