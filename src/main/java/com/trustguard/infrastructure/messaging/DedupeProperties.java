package com.trustguard.infrastructure.messaging;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings of the consumer dedupe (Rulings 159 and 166), bound from trustguard.messaging.consumer.dedupe. A bad
 * value stops startup with an IllegalStateException (Ruling 2) that names the property and never contains the value.
 *
 * @param enabled false switches dedupe off; true by default
 * @param ttl     how long a marker lives; 24 hours by default, at least one minute and at most seven days
 */
@ConfigurationProperties("trustguard.messaging.consumer.dedupe")
public record DedupeProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("24h") Duration ttl) {
    private static final String PROPERTY_TTL = "trustguard.messaging.consumer.dedupe.ttl";
    private static final Duration MIN_TTL = Duration.ofMinutes(1);
    private static final Duration MAX_TTL = Duration.ofDays(7);

    //validates the marker lifetime
    public DedupeProperties{
        if(ttl== null || ttl.compareTo(MIN_TTL) < 0 || ttl.compareTo(MAX_TTL) > 0){
            throw new IllegalStateException(PROPERTY_TTL+ " must be at least one minute and at most seven days.");
        }
    }
}
