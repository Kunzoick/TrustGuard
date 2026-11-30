package com.trustguard.infrastructure.messaging;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings of the outbox poller (Rulings 135 and 136), bound from the trustguard.outbox prefix and validated at
 * startup. A value outside its range stops the application with an IllegalStateException (Ruling 2) whose message
 * names the property and the allowed range and never contains the configured value.
 *
 * @param maxAttempts failed attempts after which a row becomes FAILED; 5 by default, 1 to 20
 * @param backoffBase delay after the first failed attempt, doubled for each further one; 2 seconds by default, a
 *                    whole number of milliseconds, at least 1 millisecond and at most one minute (the repository
 *                    computes the delay in milliseconds, so a finer value would silently be cut)
 * @param batchSize   rows claimed per batch; 20 by default, 1 to 500
 */
@ConfigurationProperties("trustguard.outbox")
public record OutboxProperties(
        @DefaultValue("5") int maxAttempts,
        @DefaultValue("2s") Duration backoffBase,
        @DefaultValue("20") int batchSize) {

    private static final String PROPERTY_MAX_ATTEMPTS = "trustguard.outbox.max-attempts";
    private static final String PROPERTY_BACKOFF_BASE = "trustguard.outbox.backoff-base";
    private static final String PROPERTY_BATCH_SIZE = "trustguard.outbox.batch-size";
    private static final int MIN_ATTEMPTS = 1;
    private static final int MAX_ATTEMPTS_LIMIT = 20;
    private static final Duration MIN_BACKOFF_BASE = Duration.ofMillis(1);
    private static final Duration MAX_BACKOFF_BASE = Duration.ofMinutes(1);
    private static final int NANOS_PER_MILLI = 1_000_000;
    private static final int MIN_BATCH_SIZE = 1;
    private static final int MAX_BATCH_SIZE = 500;

    /** Validates all three settings. */
    public OutboxProperties {
        requireInRange(maxAttempts, MIN_ATTEMPTS, MAX_ATTEMPTS_LIMIT, PROPERTY_MAX_ATTEMPTS);
        if (backoffBase == null || backoffBase.compareTo(MIN_BACKOFF_BASE) < 0
                || backoffBase.compareTo(MAX_BACKOFF_BASE) > 0 || backoffBase.getNano() % NANOS_PER_MILLI != 0) {
            throw new IllegalStateException(PROPERTY_BACKOFF_BASE + " must be a whole number of milliseconds, "
                    + "at least " + MIN_BACKOFF_BASE + " and at most " + MAX_BACKOFF_BASE + ".");
        }
        requireInRange(batchSize, MIN_BATCH_SIZE, MAX_BATCH_SIZE, PROPERTY_BATCH_SIZE);
    }

    private static void requireInRange(int value, int min, int max, String property) {
        if (value < min || value > max) {
            throw new IllegalStateException(property + " must be between " + min + " and " + max + ".");
        }
    }
}