package com.trustguard.shared.messaging;

/**
 * Processes one signal message (Ruling 156). Delivery is at-least-once: the same message can arrive again after a
 * crash, a lost connection or a publisher retry, so a handler must be idempotent in effect.
 *
 * <p>A handler reports a failure by throwing. A retryable
 * {@link com.trustguard.shared.error.SignalHandlingException} is tried again a bounded number of times, then the
 * message is dead-lettered. Any other exception dead-letters the message at once. Returning normally means the
 * message is done and is acknowledged.
 */
@FunctionalInterface
public interface SignalHandler {

    /**
     * Handles one message.
     *
     * @param message the message to handle
     */
    void handle(SignalMessage message);
}