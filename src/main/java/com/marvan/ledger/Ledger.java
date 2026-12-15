package com.marvan.ledger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Append-only double-entry ledger.
 *
 * <p>Every transaction is a set of signed legs (credit positive, debit negative) in a single currency.
 * A transaction is rejected unless its legs sum to exactly zero, so the sum of all balances in a currency
 * is zero at all times. Posting is atomic: either every leg is recorded or none are.
 */
public final class Ledger {

    public record Leg(String accountId, long amountMinor) {}

    public record Entry(long seq, String transactionId, String accountId, String currency, long amountMinor) {}

    private final List<Entry> entries = new ArrayList<>();
    private final Map<String, Long> balances = new HashMap<>();
    private final Set<String> transactionIds = new HashSet<>();
    private long seq = 0;

    public synchronized void post(String transactionId, String currency, List<Leg> legs) {
        if (transactionId == null || transactionId.isBlank()) {
            throw new IllegalArgumentException("transactionId is required");
        }
        if (legs == null || legs.size() < 2) {
            throw new IllegalArgumentException("a transaction needs at least two legs");
        }
        if (transactionIds.contains(transactionId)) {
            throw new IllegalStateException("transaction already posted: " + transactionId);
        }
        long sum = 0;
        for (Leg leg : legs) {
            if (leg.amountMinor() == 0) {
                throw new IllegalArgumentException("legs must be non-zero");
            }
            sum = Math.addExact(sum, leg.amountMinor());
        }
        if (sum != 0) {
            throw new IllegalArgumentException("legs must sum to zero, got " + sum);
        }

        // Validation passed; apply all legs.
        transactionIds.add(transactionId);
        for (Leg leg : legs) {
            entries.add(new Entry(++seq, transactionId, leg.accountId(), currency, leg.amountMinor()));
            balances.merge(key(leg.accountId(), currency), leg.amountMinor(), Math::addExact);
        }
    }

    public synchronized long balance(String accountId, String currency) {
        return balances.getOrDefault(key(accountId, currency), 0L);
    }

    /** Sum of every account balance in the currency. Must always be zero. */
    public synchronized long totalBalance(String currency) {
        long total = 0;
        for (Map.Entry<String, Long> e : balances.entrySet()) {
            if (e.getKey().endsWith("|" + currency)) {
                total += e.getValue();
            }
        }
        return total;
    }

    /** True if, for every currency, all balances net to zero. */
    public synchronized boolean isBalanced() {
        Map<String, Long> perCurrency = new HashMap<>();
        for (Entry e : entries) {
            perCurrency.merge(e.currency(), e.amountMinor(), Long::sum);
        }
        return perCurrency.values().stream().allMatch(v -> v == 0L);
    }

    public synchronized List<Entry> entriesFor(String transactionId) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries) {
            if (e.transactionId().equals(transactionId)) {
                out.add(e);
            }
        }
        return out;
    }

    private static String key(String accountId, String currency) {
        return accountId + "|" + currency;
    }
}
