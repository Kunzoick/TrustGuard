package com.trustguard.infrastructure.messaging;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings of the outbox poller (Rulings 148, 149 as amended again by 168, and 153), bound from
 * trustguard.outbox.poller and validated at startup. A bad value stops the application with an IllegalStateException
 * (Ruling 2) that names the property and never contains the value. The poll delay is also written in
 * application.yml, because the @Scheduled annotation resolves it as a placeholder; a test pins the two defaults to
 * each other (Ruling 153, D4).
 *
 * <p>Rule 9.9: every shutdown phase has 30 seconds, and a batch also needs its database work and commit after the
 * last publish, so batchDeadline plus confirmTimeout must not exceed 25 seconds (inclusive).
 *
 * @param pollDelay      delay between two poll cycles; 1 second by default
 * @param confirmTimeout longest wait for one broker confirm (Rule 9.8); 5 seconds by default
 * @param batchDeadline  longest time one batch keeps publishing; 20 seconds by default
 * @param maxPollBackoff longest poll delay while the broker is unreachable; 30 seconds by default
 */
@ConfigurationProperties("trustguard.outbox.poller")
public record OutboxPollerProperties(
        @DefaultValue("1s") Duration pollDelay,
        @DefaultValue("5s") Duration confirmTimeout,
        @DefaultValue("20s") Duration batchDeadline,
        @DefaultValue("30s") Duration maxPollBackoff) {

    private static final String PROPERTY_POLL_DELAY = "trustguard.outbox.poller.poll-delay";
    private static final String PROPERTY_CONFIRM_TIMEOUT = "trustguard.outbox.poller.confirm-timeout";
    private static final String PROPERTY_BATCH_DEADLINE = "trustguard.outbox.poller.batch-deadline";
    private static final String PROPERTY_MAX_POLL_BACKOFF = "trustguard.outbox.poller.max-poll-backoff";
    private static final Duration MIN_DURATION = Duration.ofMillis(1);
    private static final Duration MAX_ONE_MINUTE = Duration.ofMinutes(1);
    private static final Duration MAX_POLL_BACKOFF_LIMIT = Duration.ofMinutes(10);
    private static final Duration MAX_BATCH_TIME = Duration.ofSeconds(25);
    private static final String ONE_MINUTE = "one minute";
    private static final String TEN_MINUTES = "ten minutes";

    /** Validates every value, then the combinations (Rule 9.9: an in-flight batch must finish in its phase). */
    public OutboxPollerProperties {
        requireRange(pollDelay, MAX_ONE_MINUTE, PROPERTY_POLL_DELAY, ONE_MINUTE);
        requireRange(confirmTimeout, MAX_ONE_MINUTE, PROPERTY_CONFIRM_TIMEOUT, ONE_MINUTE);
        requireRange(batchDeadline, MAX_ONE_MINUTE, PROPERTY_BATCH_DEADLINE, ONE_MINUTE);
        requireRange(maxPollBackoff, MAX_POLL_BACKOFF_LIMIT, PROPERTY_MAX_POLL_BACKOFF, TEN_MINUTES);
        if (confirmTimeout.compareTo(batchDeadline) >= 0) {
            throw new IllegalStateException(PROPERTY_CONFIRM_TIMEOUT + " must be below "
                    + PROPERTY_BATCH_DEADLINE + ".");
        }
        if (batchDeadline.plus(confirmTimeout).compareTo(MAX_BATCH_TIME) > 0) {
            throw new IllegalStateException(PROPERTY_BATCH_DEADLINE + " and " + PROPERTY_CONFIRM_TIMEOUT
                    + " together must not exceed twenty-five seconds.");
        }
        if (maxPollBackoff.compareTo(pollDelay) < 0) {
            throw new IllegalStateException(PROPERTY_MAX_POLL_BACKOFF + " must not be below "
                    + PROPERTY_POLL_DELAY + ".");
        }
    }

    private static void requireRange(Duration value, Duration max, String property, String maxInWords) {
        if (value == null || value.compareTo(MIN_DURATION) < 0 || value.compareTo(max) > 0) {
            throw new IllegalStateException(property + " must be at least one millisecond and at most "
                    + maxInWords + ".");
        }
    }
}