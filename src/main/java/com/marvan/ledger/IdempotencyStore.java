package com.marvan.ledger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/**
 * Makes a mutating operation safe to retry.
 *
 * <p>The first caller for a (scope, key) pair runs the action; its result is stored. Any later caller with the
 * same key and the same request fingerprint gets the stored result and does <em>not</em> re-run the action.
 * Callers that arrive while the first is still running wait for it, so concurrent duplicates also execute once.
 * Reusing a key with a different fingerprint is a client bug and is rejected.
 *
 * <p>If the action throws, the key is released so the client can retry with the same key.
 */
public final class IdempotencyStore {

    public record Result<T>(T value, boolean replayed) {}

    private record Slot(String fingerprint, CompletableFuture<Object> future) {}

    private final ConcurrentMap<String, Slot> slots = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public <T> Result<T> execute(String scope, String key, String fingerprint, Supplier<T> action) {
        String slotKey = scope + ":" + key;
        Slot mine = new Slot(fingerprint, new CompletableFuture<>());
        Slot existing = slots.putIfAbsent(slotKey, mine);

        if (existing == null) {
            try {
                T value = action.get();
                mine.future().complete(value);
                return new Result<>(value, false);
            } catch (RuntimeException e) {
                slots.remove(slotKey, mine);
                mine.future().completeExceptionally(e);
                throw e;
            }
        }

        if (!existing.fingerprint().equals(fingerprint)) {
            throw ApiException.idempotencyConflict();
        }
        try {
            return new Result<>((T) existing.future().get(), true);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for in-flight request", e);
        }
    }

    public static String fingerprint(String canonicalRequest) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalRequest.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
