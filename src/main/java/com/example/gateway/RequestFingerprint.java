package com.example.gateway;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * HMAC-SHA256 of the card number, expiry, amount and currency, keyed by {@code gateway.fingerprint-secret}
 * (ADR-0005). Two requests have "the same details" when their fingerprints match; the CVV isn't included (BR-014).
 * The fingerprint is how request keys are matched; the full card number is stored only until the payment is final
 * (BR-013, ADR-0005), and only the last four digits are ever returned (BR-005).
 */
@Component
class RequestFingerprint {

    private static final String ALGORITHM = "HmacSHA256";

    private final SecretKeySpec key;

    RequestFingerprint(@Value("${gateway.fingerprint-secret}") String secret) {
        this.key = new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), ALGORITHM);
    }

    String of(PaymentRequest request) {
        String details = String.join(
                "|",
                request.cardNumber(),
                String.valueOf(request.expiryMonth()),
                String.valueOf(request.expiryYear()),
                String.valueOf(request.amount()),
                request.currency());
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            return HexFormat.of().formatHex(mac.doFinal(details.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }
}
