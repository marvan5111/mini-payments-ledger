# mini-payments-ledger

A small payments backend in Java that gets the hard parts of money movement right: **idempotent requests**,
a **double-entry ledger**, **race-free refunds**, and **signed, retried webhooks**. Built to mirror the
patterns used by payment APIs such as Stripe's.

- Java 17, Javalin 6, Jackson, JUnit 5, Maven
- In-memory storage (deliberate: the focus is correctness and concurrency, not persistence)

## Run

```bash
mvn test                       # run the test suite
mvn exec:java                  # start on http://localhost:7070  (PORT env var to change)

# optional webhooks
WEBHOOK_URL=http://localhost:9000/hook WEBHOOK_SECRET=whsec_demo mvn exec:java
```

## API

| Method | Path | Notes |
|---|---|---|
| POST | `/payments` | Requires `Idempotency-Key` header. Body: `customerId, merchantId, amount (minor units), currency` |
| GET | `/payments/{id}` | Status: `succeeded`, `partially_refunded`, `refunded` |
| POST | `/refunds` | Requires `Idempotency-Key`. Body: `paymentId, amount` |
| GET | `/accounts/{customer\|merchant}/{id}/balance?currency=USD` | Balance from the ledger |
| GET | `/ledger/check` | `{"balanced": true}` if all balances net to zero |

```bash
curl -X POST localhost:7070/payments \
  -H 'Idempotency-Key: order-1001' -H 'Content-Type: application/json' \
  -d '{"customerId":"cus_1","merchantId":"mer_1","amount":2500,"currency":"USD"}'
# Repeat the exact same command: 200 + `Idempotent-Replayed: true`, same payment, no second charge.
```

| Status | When |
|---|---|
| 201 | Created |
| 200 | Idempotent replay of an earlier request |
| 400 | Invalid input or missing `Idempotency-Key` |
| 404 | Unknown payment |
| 409 | Same key reused with a *different* body |
| 422 | Refund exceeds the refundable amount |

## Design decisions

**Idempotency.** `IdempotencyStore` keys each request by `(operation, Idempotency-Key)` and stores a SHA-256
fingerprint of the request. A retry with the same key returns the stored result without re-running the action.
A retry with the same key but a different body is a client bug, so it returns 409 instead of silently doing
something else. Duplicates that arrive *while the first is still running* wait on the same future, so even a
burst of concurrent retries executes once. If the action fails, the key is released so the client can retry.

**Double-entry ledger.** Every movement is one atomic transaction of signed legs that must sum to exactly
zero, so money can never be created or destroyed. A payment debits the customer and credits the merchant; a
refund is the reverse. `/ledger/check` and the tests assert that the books always balance. Amounts are `long`
minor units (cents), never floating point.

**Refund races.** Two simultaneous refunds could both pass a "is there enough left?" check and over-refund.
Refunds run inside `ConcurrentHashMap.compute` on the payment, which serialises them per payment: the check,
the ledger posting and the update happen as one step. A test fires 12 concurrent refunds with *different* keys at
a payment of 100 for 30 each, and exactly 3 succeed.

**Webhooks.** Payloads are signed with HMAC-SHA256 over `"<timestamp>.<body>"` (header `t=...,v1=...`).
Binding the timestamp and rejecting stale ones prevents replay; signatures are compared in constant time. Delivery
retries with exponential backoff on network errors and non-2xx responses. The signature is computed once, so every
retry carries identical bytes and the receiver can de-duplicate. Events fire only for newly created objects, not for
idempotent replays.

## Known limitations

- State is in memory and lost on restart. A production version would use a database with a unique constraint on
  the idempotency key, and an outbox table for reliable webhook delivery.
- Idempotency keys never expire (Stripe expires them after 24 hours).
- No authentication, no overdraft checks on customer accounts (the ledger records the balance as negative).
- Webhook retries happen in-process; they do not survive a crash.

## Tests

`mvn test` runs 4 test classes covering: ledger invariants, idempotent replay, concurrent duplicate requests,
key-reuse conflicts, over-refund protection, concurrent refunds, webhook signing/verification (tampering,
wrong secret, replay, forged timestamp), retry/backoff behaviour, and end-to-end HTTP behaviour.
