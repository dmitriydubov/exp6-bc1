package com.example.billing.application;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verifies HMAC-SHA256 webhook signatures over raw request bytes within a replay tolerance window.
 */
public final class WebhookSignatureVerifier {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final int MAX_HEADER_LENGTH = 160;
    private static final Pattern HEADER_PATTERN = Pattern.compile("^t=(\\d{1,18}),v1=([^,\\s]{1,128})$");

    private final byte[] secretBytes;
    private final Duration tolerance;
    private final Clock clock;

    public WebhookSignatureVerifier(WebhookSettings settings, Clock clock) {
        this.secretBytes = settings.webhookSecret().getBytes(StandardCharsets.UTF_8);
        this.tolerance = settings.signatureTolerance();
        this.clock = clock;
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.length() > MAX_HEADER_LENGTH) {
            throw BillingException.unauthorized("INVALID_SIGNATURE", "Gateway-Signature");
        }
        Matcher matcher = HEADER_PATTERN.matcher(signatureHeader);
        if (!matcher.matches()) {
            throw BillingException.unauthorized("INVALID_SIGNATURE", "Gateway-Signature");
        }
        String timestampRaw = matcher.group(1);
        String providedSignature = matcher.group(2);
        verifyFreshness(Long.parseLong(timestampRaw));
        verifyHmac(timestampRaw, rawBody, providedSignature);
    }

    private void verifyFreshness(long timestampSeconds) {
        Instant now = clock.instant();
        final Duration age;
        try {
            age = Duration.ofSeconds(Math.subtractExact(now.getEpochSecond(), timestampSeconds), now.getNano()).abs();
        } catch (ArithmeticException ex) {
            throw BillingException.unauthorized("STALE_SIGNATURE", "t");
        }
        if (age.compareTo(tolerance) > 0) {
            throw BillingException.unauthorized("STALE_SIGNATURE", "t");
        }
    }

    private void verifyHmac(String timestampRaw, byte[] rawBody, String providedSignature) {
        byte[] expectedHex = computeExpectedHex(timestampRaw, rawBody);
        byte[] actualBytes = providedSignature.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expectedHex, actualBytes)) {
            throw BillingException.unauthorized("INVALID_SIGNATURE", "v1");
        }
    }

    private byte[] computeExpectedHex(String timestampRaw, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALGORITHM));
            mac.update(timestampRaw.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) '.');
            byte[] digest = mac.doFinal(rawBody == null ? new byte[0] : rawBody);
            return HexFormat.of().formatHex(digest).getBytes(StandardCharsets.UTF_8);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable", ex);
        }
    }
}
