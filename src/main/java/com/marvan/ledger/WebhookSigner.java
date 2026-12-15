package com.marvan.ledger;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signs and verifies webhook payloads with HMAC-SHA256.
 *
 * <p>Header format: {@code t=<unix seconds>,v1=<hex hmac>} where the HMAC covers {@code "<t>.<payload>"}.
 * Binding the timestamp into the signature, and rejecting old timestamps, defends against replayed requests.
 * Signatures are compared in constant time.
 */
public final class WebhookSigner {

    private WebhookSigner() {}

    public static String sign(String secret, long timestampSeconds, String payload) {
        return "t=" + timestampSeconds + ",v1=" + hmacHex(secret, timestampSeconds + "." + payload);
    }

    public static boolean verify(String secret, String header, String payload,
                                 long toleranceSeconds, long nowSeconds) {
        if (header == null) return false;
        Long timestamp = null;
        String signature = null;
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) continue;
            if (kv[0].equals("t")) {
                try {
                    timestamp = Long.parseLong(kv[1]);
                } catch (NumberFormatException e) {
                    return false;
                }
            } else if (kv[0].equals("v1")) {
                signature = kv[1];
            }
        }
        if (timestamp == null || signature == null) return false;
        if (Math.abs(nowSeconds - timestamp) > toleranceSeconds) return false;

        String expected = hmacHex(secret, timestamp + "." + payload);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                signature.getBytes(StandardCharsets.UTF_8));
    }

    private static String hmacHex(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException(e);
        }
    }
}
