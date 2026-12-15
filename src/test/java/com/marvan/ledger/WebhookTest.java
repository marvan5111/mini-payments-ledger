package com.marvan.ledger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WebhookTest {

    private static final String SECRET = "whsec_test";
    private static final String BODY = "{\"type\":\"payment.succeeded\"}";

    @Test
    void validSignatureVerifies() {
        String header = WebhookSigner.sign(SECRET, 1_000, BODY);
        assertTrue(WebhookSigner.verify(SECRET, header, BODY, 300, 1_100));
    }

    @Test
    void tamperedBodyIsRejected() {
        String header = WebhookSigner.sign(SECRET, 1_000, BODY);
        assertFalse(WebhookSigner.verify(SECRET, header, BODY + " ", 300, 1_000));
    }

    @Test
    void wrongSecretIsRejected() {
        String header = WebhookSigner.sign(SECRET, 1_000, BODY);
        assertFalse(WebhookSigner.verify("whsec_other", header, BODY, 300, 1_000));
    }

    @Test
    void oldTimestampIsRejectedAsReplay() {
        String header = WebhookSigner.sign(SECRET, 1_000, BODY);
        assertFalse(WebhookSigner.verify(SECRET, header, BODY, 300, 1_000 + 301));
    }

    @Test
    void forgedTimestampInvalidatesSignature() {
        String header = WebhookSigner.sign(SECRET, 1_000, BODY);
        String forged = header.replace("t=1000", "t=2000");
        assertFalse(WebhookSigner.verify(SECRET, forged, BODY, 300, 2_000));
    }

    @Test
    void malformedHeadersAreRejected() {
        assertFalse(WebhookSigner.verify(SECRET, null, BODY, 300, 1_000));
        assertFalse(WebhookSigner.verify(SECRET, "garbage", BODY, 300, 1_000));
        assertFalse(WebhookSigner.verify(SECRET, "t=abc,v1=00", BODY, 300, 1_000));
        assertFalse(WebhookSigner.verify(SECRET, "t=1000", BODY, 300, 1_000));
    }

    @Test
    void retriesUntilSuccessWithExponentialBackoff() {
        int[] statuses = {500, 503, 200};
        int[] calls = {0};
        List<Long> sleeps = new ArrayList<>();
        List<Map<String, String>> seenHeaders = new ArrayList<>();
        WebhookDispatcher d = new WebhookDispatcher((url, body, headers) -> {
            seenHeaders.add(headers);
            return statuses[calls[0]++];
        }, SECRET, 5, 100, sleeps::add);

        var delivery = d.deliver("http://x", BODY, 1_000);

        assertTrue(delivery.delivered());
        assertEquals(3, delivery.attempts());
        assertEquals(List.of(100L, 200L), sleeps);
        assertEquals(1, seenHeaders.stream().map(h -> h.get("Ledger-Signature")).distinct().count(),
                "retries must reuse the same signature");
        assertTrue(WebhookSigner.verify(SECRET, seenHeaders.get(0).get("Ledger-Signature"), BODY, 300, 1_000));
    }

    @Test
    void retriesOnNetworkErrorThenGivesUp() {
        int[] calls = {0};
        List<Long> sleeps = new ArrayList<>();
        WebhookDispatcher d = new WebhookDispatcher((url, body, headers) -> {
            calls[0]++;
            throw new IOException("connection refused");
        }, SECRET, 3, 50, sleeps::add);

        var delivery = d.deliver("http://x", BODY, 1_000);

        assertFalse(delivery.delivered());
        assertEquals(3, delivery.attempts());
        assertEquals(3, calls[0]);
        assertEquals(List.of(50L, 100L), sleeps, "no sleep after the final attempt");
    }

    @Test
    void successOnFirstAttemptDoesNotSleep() {
        List<Long> sleeps = new ArrayList<>();
        WebhookDispatcher d = new WebhookDispatcher((u, b, h) -> 204, SECRET, 3, 50, sleeps::add);
        var delivery = d.deliver("http://x", BODY, 1_000);
        assertTrue(delivery.delivered());
        assertEquals(1, delivery.attempts());
        assertTrue(sleeps.isEmpty());
    }
}
