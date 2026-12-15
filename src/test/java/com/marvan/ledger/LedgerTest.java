package com.marvan.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class LedgerTest {

    @Test
    void balancedTransactionUpdatesBalances() {
        Ledger ledger = new Ledger();
        ledger.post("t1", "USD", List.of(new Ledger.Leg("a", -500), new Ledger.Leg("b", 500)));
        assertEquals(-500, ledger.balance("a", "USD"));
        assertEquals(500, ledger.balance("b", "USD"));
        assertEquals(0, ledger.totalBalance("USD"));
        assertTrue(ledger.isBalanced());
    }

    @Test
    void unbalancedTransactionIsRejectedAndNothingIsRecorded() {
        Ledger ledger = new Ledger();
        assertThrows(IllegalArgumentException.class,
                () -> ledger.post("t1", "USD", List.of(new Ledger.Leg("a", -500), new Ledger.Leg("b", 400))));
        assertEquals(0, ledger.balance("a", "USD"));
        assertEquals(0, ledger.balance("b", "USD"));
        assertTrue(ledger.entriesFor("t1").isEmpty());
    }

    @Test
    void singleLegAndZeroLegAreRejected() {
        Ledger ledger = new Ledger();
        assertThrows(IllegalArgumentException.class,
                () -> ledger.post("t1", "USD", List.of(new Ledger.Leg("a", 0))));
        assertThrows(IllegalArgumentException.class,
                () -> ledger.post("t2", "USD", List.of(new Ledger.Leg("a", 0), new Ledger.Leg("b", 0))));
    }

    @Test
    void sameTransactionIdCannotBePostedTwice() {
        Ledger ledger = new Ledger();
        List<Ledger.Leg> legs = List.of(new Ledger.Leg("a", -1), new Ledger.Leg("b", 1));
        ledger.post("t1", "USD", legs);
        assertThrows(IllegalStateException.class, () -> ledger.post("t1", "USD", legs));
        assertEquals(1, ledger.balance("b", "USD"));
    }

    @Test
    void currenciesAreKeptSeparate() {
        Ledger ledger = new Ledger();
        ledger.post("t1", "USD", List.of(new Ledger.Leg("a", -100), new Ledger.Leg("b", 100)));
        ledger.post("t2", "INR", List.of(new Ledger.Leg("a", -7), new Ledger.Leg("b", 7)));
        assertEquals(-100, ledger.balance("a", "USD"));
        assertEquals(-7, ledger.balance("a", "INR"));
        assertTrue(ledger.isBalanced());
    }
}
