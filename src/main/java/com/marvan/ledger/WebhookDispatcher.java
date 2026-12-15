package com.marvan.ledger;

import java.io.IOException;
import java.util.Map;
import java.util.function.LongConsumer;

/**
 * Delivers a signed webhook, retrying with exponential backoff on network errors and non-2xx responses.
 * The transport and the sleeper are injectable so retry behaviour is unit-testable without real I/O or waiting.
 */
public final class WebhookDispatcher {

    @FunctionalInterface
    public interface Transport {
        /** Returns the HTTP status code; throws IOException on network failure. */
        int post(String url, String body, Map<String, String> headers) throws IOException;
    }

    public record Delivery(boolean delivered, int attempts) {}

    private final Transport transport;
    private final String secret;
    private final int maxAttempts;
    private final long baseDelayMillis;
    private final LongConsumer sleeper;

    public WebhookDispatcher(Transport transport, String secret, int maxAttempts,
                             long baseDelayMillis, LongConsumer sleeper) {
        if (maxAttempts < 1) throw new IllegalArgumentException("maxAttempts must be >= 1");
        this.transport = transport;
        this.secret = secret;
        this.maxAttempts = maxAttempts;
        this.baseDelayMillis = baseDelayMillis;
        this.sleeper = sleeper;
    }

    public Delivery deliver(String url, String payload, long timestampSeconds) {
        // Sign once: every retry carries the same body and signature, so the receiver can de-duplicate.
        Map<String, String> headers = Map.of(
                "Content-Type", "application/json",
                "Ledger-Signature", WebhookSigner.sign(secret, timestampSeconds, payload));

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                int status = transport.post(url, payload, headers);
                if (status >= 200 && status < 300) {
                    return new Delivery(true, attempt);
                }
            } catch (IOException ignored) {
                // fall through to retry
            }
            if (attempt < maxAttempts) {
                sleeper.accept(baseDelayMillis * (1L << (attempt - 1)));
            }
        }
        return new Delivery(false, maxAttempts);
    }
}
