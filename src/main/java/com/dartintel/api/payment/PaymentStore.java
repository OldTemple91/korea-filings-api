package com.dartintel.api.payment;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Locale;

/**
 * Replay guard for x402 payment signatures. Each verified payment
 * header (v2 {@code PAYMENT-SIGNATURE} or legacy {@code X-PAYMENT})
 * is hashed (SHA-256 hex) and registered here with a short TTL;
 * a second request carrying the same signature is rejected before the
 * facilitator is ever called. The store also offers release() so a
 * non-2xx controller outcome does not double-charge a client that
 * retries.
 */
@Component
@RequiredArgsConstructor
public class PaymentStore {

    static final String KEY_PREFIX = "payment_sig:";

    static final String UNCONFIRMED_KEY_PREFIX = "payment_unconfirmed:";
    static final Duration UNCONFIRMED_WINDOW = Duration.ofDays(1);

    private final StringRedisTemplate redisTemplate;
    private final X402Properties props;

    /** Returns true on first registration, false if the signature is already on file. */
    public boolean registerIfAbsent(String signatureHash) {
        Boolean set = redisTemplate.opsForValue().setIfAbsent(
                KEY_PREFIX + signatureHash,
                "1",
                Duration.ofSeconds(props.replay().ttlSeconds())
        );
        return Boolean.TRUE.equals(set);
    }

    /**
     * Returns true for a payer's first unconfirmed settlement in the
     * window. Bounds what a payer can receive without a proven transfer.
     */
    public boolean registerUnconfirmed(String payer) {
        Boolean set = redisTemplate.opsForValue().setIfAbsent(
                UNCONFIRMED_KEY_PREFIX + String.valueOf(payer).toLowerCase(Locale.ROOT), "1", UNCONFIRMED_WINDOW);
        return Boolean.TRUE.equals(set);
    }

    /** Frees a previously registered signature — caller must know the request did not settle. */
    public void release(String signatureHash) {
        redisTemplate.delete(KEY_PREFIX + signatureHash);
    }
}
