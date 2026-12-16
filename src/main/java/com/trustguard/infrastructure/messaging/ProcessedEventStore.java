package com.trustguard.infrastructure.messaging;
import com.trustguard.shared.messaging.SignalMessage;

/**
 * Remembers which events a consumer has already processed (Rulings 159 and 166). It is an optimization, not a
 * transaction: a handler must stay idempotent in effect (Ruling 156). Implementations fail open: they never throw
 * because their backing store is unavailable.
 */
public interface ProcessedEventStore {
    //asks whether the event was processed before
    boolean isProcessed(SignalMessage message);

    //records that the event was processed. A failure is logged & never thrown
    void markProcessed(SignalMessage message);
}
