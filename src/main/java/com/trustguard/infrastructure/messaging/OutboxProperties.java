package com.trustguard.infrastructure.messaging;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings of the outbox poller (Rulings 135, 136 and 152), bound from the trustguard.outbox prefix and validated
 * at startup. A value outside its range stops the application with an IllegalStateException (Ruling 2) whose
 * message names the property and the allowed range and never contains the configured value.
 *
 * <p>Ruling 152: the settings are also checked together. The longest scheduled retry delay,
 * backoffBase * 2^(maxAttempts - 2) for maxAttempts of 2 or more, must not exceed one hour (inclusive). Each value
 * alone can be in range while the pair parks a row for months (20 attempts with a one minute base is about 182
 * days). With one attempt there is no retry delay and the check is skipped. The same formula computes the delay
 * the poller schedules ({@link #delayAfterFailure(int)}), so the check and the repository cannot drift apart.
 *
 * @param maxAttempts failed attempts after which a row becomes FAILED; 5 by default, 1 to 20; together with
 *                    backoffBase the longest retry delay must not exceed one hour
 * @param backoffBase delay after the first failed attempt, doubled for each further one; 2 seconds by default, a
 *                    whole number of milliseconds, at least 1 millisecond and at most one minute (the repository
 *                    computes the delay in milliseconds, so a finer value would silently be cut); together with
 *                    maxAttempts the longest retry delay must not exceed one hour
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
    private static final Duration MAX_RETRY_DELAY = Duration.ofHours(1);
    private static final int MIN_ATTEMPTS_WITH_DELAY = 2;
    private static final int MIN_FAILURE_NUMBER = 1;
    private static final String MESSAGE_FAILURE_NUMBER = "failureNumber must be at least 1.";

    /** Validates all three settings, then the longest retry delay they allow (Ruling 152). */
    public OutboxProperties {
        requireInRange(maxAttempts, MIN_ATTEMPTS, MAX_ATTEMPTS_LIMIT, PROPERTY_MAX_ATTEMPTS);
        if (backoffBase == null || backoffBase.compareTo(MIN_BACKOFF_BASE) < 0
                || backoffBase.compareTo(MAX_BACKOFF_BASE) > 0 || backoffBase.getNano() % NANOS_PER_MILLI != 0) {
            throw new IllegalStateException(PROPERTY_BACKOFF_BASE + " must be a whole number of milliseconds, "
                    + "at least " + MIN_BACKOFF_BASE + " and at most " + MAX_BACKOFF_BASE + ".");
        }
        requireInRange(batchSize, MIN_BATCH_SIZE, MAX_BATCH_SIZE, PROPERTY_BATCH_SIZE);
        if (maxAttempts >= MIN_ATTEMPTS_WITH_DELAY
                && retryDelay(backoffBase, maxAttempts - 1).compareTo(MAX_RETRY_DELAY) > 0) {
            throw new IllegalStateException(PROPERTY_MAX_ATTEMPTS + " and " + PROPERTY_BACKOFF_BASE
                    + " together allow a longest retry delay of more than one hour; lower one of them.");
        }
    }

    /**
     * The delay scheduled after the given failed attempt: backoffBase * 2^(failureNumber - 1) (Ruling 136).
     *
     * @param failureNumber the number of failed attempts so far, at least 1
     * @return the delay before the next attempt
     * @throws IllegalArgumentException if failureNumber is below 1
     */
    public Duration delayAfterFailure(int failureNumber) {
        return retryDelay(backoffBase, failureNumber);
    }

    // The one place the delay formula lives. Static, because the compact constructor runs before the fields exist.
    private static Duration retryDelay(Duration base, int failureNumber) {
        if (failureNumber < MIN_FAILURE_NUMBER) {
            throw new IllegalArgumentException(MESSAGE_FAILURE_NUMBER);
        }
        return base.multipliedBy(1L << (failureNumber - 1));
    }

    private static void requireInRange(int value, int min, int max, String property) {
        if (value < min || value > max) {
            throw new IllegalStateException(property + " must be between " + min + " and " + max + ".");
        }
    }
}