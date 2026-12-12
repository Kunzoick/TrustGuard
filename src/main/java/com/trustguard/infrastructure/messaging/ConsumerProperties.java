package com.trustguard.infrastructure.messaging;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings of the two consumers (Rulings 158, 161 and 162), bound from trustguard.messaging.consumer. A bad value
 * stops startup with an IllegalStateException (Ruling 2) that names the property and never contains the value.
 *
 * <p>The longest total retry delay, backoffBase * (2^(maxAttempts - 1) - 1), must not exceed five seconds: the
 * retries sleep on the consumer thread, and up to ten prefetched messages wait unacknowledged behind it.
 *
 * @param enabled         false keeps both consumers off; true by default
 * @param maxAttempts     handler attempts for a retryable failure; 3 by default, 1 to 10
 * @param backoffBase     delay after the first failed attempt, doubled each time; 100 milliseconds by default,
 *                        a whole number of milliseconds, at most five seconds
 * @param shutdownTimeout how long a stopping container waits for the running message; 10 seconds by default,
 *                        at most thirty seconds
 */
@ConfigurationProperties("trustguard.messaging.consumer")
public record ConsumerProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("3") int maxAttempts,
        @DefaultValue("100ms") Duration backoffBase,
        @DefaultValue("10s") Duration shutdownTimeout) {
    private static final String PROPERTY_MAX_ATTEMPTS = "trustguard.messaging.consumer.max-attempts";
    private static final String PROPERTY_BACKOFF_BASE = "trustguard.messaging.consumer.backoff-base";
    private static final String PROPERTY_SHUTDOWN_TIMEOUT = "trustguard.messaging.consumer.shutdown-timeout";
    private static final int MIN_ATTEMPTS = 1;
    private static final int MAX_ATTEMPTS_LIMIT = 10;
    private static final Duration MIN_DURATION = Duration.ofMillis(1);
    private static final Duration MAX_BACKOFF_BASE = Duration.ofSeconds(5);
    private static final Duration MAX_TOTAL_DELAY = Duration.ofSeconds(5);
    private static final Duration MAX_SHUTDOWN_TIMEOUT = Duration.ofSeconds(30);
    private static final int NANOS_PER_MILLI = 1_000_000;
    private static final int MIN_FAILURE_NUMBER = 1;
    private static final String MESSAGE_FAILURE_NUMBER = "failureNumber must be at least 1.";

    //validates every value, then the longest total delay they allow
    public ConsumerProperties{
        if(maxAttempts < MIN_ATTEMPTS || maxAttempts > MAX_ATTEMPTS_LIMIT){
            throw new IllegalStateException(PROPERTY_MAX_ATTEMPTS+ " must be between "+ MIN_ATTEMPTS+ " and "
            + MAX_ATTEMPTS_LIMIT+ ".");
        }
        if(backoffBase== null || backoffBase.compareTo(MIN_DURATION) < 0 || backoffBase.compareTo(MAX_BACKOFF_BASE)
        > 0 || backoffBase.getNano() % NANOS_PER_MILLI !=0){
          throw new IllegalStateException(PROPERTY_BACKOFF_BASE+ " must be a whole number of millseconds,"
          + "at least one millisecond and at most five seconds.");
        }
        if(shutdownTimeout== null || shutdownTimeout.compareTo(MIN_DURATION) <0 ||
                shutdownTimeout.compareTo(MAX_SHUTDOWN_TIMEOUT) >0){
            throw new IllegalStateException(PROPERTY_SHUTDOWN_TIMEOUT+
                    " must be atleast one milli-sec & at most 30sec");
        }
        Duration total= backoffBase.multipliedBy((1L << (maxAttempts - 1)) - 1);
        if(total.compareTo(MAX_TOTAL_DELAY) >0){
            throw new IllegalStateException(PROPERTY_MAX_ATTEMPTS+ " and " + PROPERTY_BACKOFF_BASE
                    + " together allow a total retry delay of more than five seconds; lower one of them.");
        }
    }
    //The delay after the given failed attempt: backoffBase * 2^(failureNum - 1).
    public Duration delayAfterFailure(int failureNumber){
        if(failureNumber < MIN_FAILURE_NUMBER){
            throw new IllegalArgumentException(MESSAGE_FAILURE_NUMBER);
        }
        return backoffBase.multipliedBy(1L << (failureNumber - 1));
    }
}
