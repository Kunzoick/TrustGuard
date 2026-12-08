package com.trustguard.infrastructure.messaging;

import java.nio.charset.StandardCharsets;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Names of the signals queue and its dead-letter exchange and queue (Rulings 146, 153 and 155), bound from the
 * trustguard.messaging prefix. Rule 2.7 leaves queue names to deployment configuration. Every name must be
 * non-blank, at most 255 bytes in UTF-8 (an AMQP short string) and must not start with the prefix the broker
 * reserves for itself. The dead-letter exchange must differ from the signals exchange, and the two queues must
 * differ. A bad value stops startup with an IllegalStateException (Ruling 2) that names the property and never
 * contains the value.
 *
 * @param queue              the queue bound to the signals exchange with signals.*
 * @param deadLetterExchange the fanout exchange that receives rejected messages
 * @param deadLetterQueue    the queue bound to the dead-letter exchange; must differ from the main queue
 */
@ConfigurationProperties("trustguard.messaging")
public record MessagingProperties(
        @DefaultValue("trustguard.signals.events") String queue,
        @DefaultValue("trustguard.signals.dlx") String deadLetterExchange,
        @DefaultValue("trustguard.signals.events.dlq") String deadLetterQueue) {

    private static final String PROPERTY_QUEUE = "trustguard.messaging.queue";
    private static final String PROPERTY_DEAD_LETTER_EXCHANGE = "trustguard.messaging.dead-letter-exchange";
    private static final String PROPERTY_DEAD_LETTER_QUEUE = "trustguard.messaging.dead-letter-queue";
    private static final int MAX_NAME_BYTES = 255;
    private static final String RESERVED_PREFIX = "amq.";

    /** Validates the three names. */
    public MessagingProperties {
        requireName(queue, PROPERTY_QUEUE);
        requireName(deadLetterExchange, PROPERTY_DEAD_LETTER_EXCHANGE);
        requireName(deadLetterQueue, PROPERTY_DEAD_LETTER_QUEUE);
        if (queue.equals(deadLetterQueue)) {
            throw new IllegalStateException(PROPERTY_QUEUE + " and " + PROPERTY_DEAD_LETTER_QUEUE + " must differ.");
        }
        if (deadLetterExchange.equals(RabbitTopologyConfig.SIGNALS_EXCHANGE)) {
            throw new IllegalStateException(PROPERTY_DEAD_LETTER_EXCHANGE
                    + " must differ from the signals exchange.");
        }
    }

    private static void requireName(String value, String property) {
        if (value == null || value.isBlank()
                || value.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES) {
            throw new IllegalStateException(property + " must not be blank and at most " + MAX_NAME_BYTES
                    + " bytes long in UTF-8.");
        }
        if (value.startsWith(RESERVED_PREFIX)) {
            throw new IllegalStateException(property + " must not start with the prefix the broker reserves.");
        }
    }
}