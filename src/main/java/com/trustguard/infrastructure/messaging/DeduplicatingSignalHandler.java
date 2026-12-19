package com.trustguard.infrastructure.messaging;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.trustguard.shared.messaging.SignalHandler;
import com.trustguard.shared.messaging.SignalMessage;

/**
 * Wraps the one {@link SignalHandler} and skips events that were already processed (Ruling 159). It is created by
 * ConsumerConfig and is never a bean, because a second SignalHandler bean would keep the consumer inert (Ruling 165).
 *
 * <p>Before the inner handler it asks the store; a known event returns at once (the consumer then acks) and logs one
 * DEBUG line. After the inner handler returns normally it writes the marker, so the marker exists before the ack. If
 * the inner handler throws, no marker is written and the exception passes through unchanged. The marker is an
 * optimization, not a transaction: a crash between handler and marker re-runs the handler, and two instances can
 * process the same duplicate at the same moment, so handlers stay idempotent. A store that throws is treated as
 * unavailable (fail open); log lines carry fixed text and the exception class name only (Rule 14.7, Ruling 118).
 */
public class DeduplicatingSignalHandler implements SignalHandler{
    private static final Logger log = LoggerFactory.getLogger(DeduplicatingSignalHandler.class);
    private static final String MESSAGE_DUPLICATE = "A duplicate signal was skipped.";
    private static final String MESSAGE_CHECK_FAILED =
            "The dedupe store failed on the check; the handler runs. exception={}";
    private static final String MESSAGE_MARK_FAILED = "The dedupe store failed on the marker write. exception={}";

    private final SignalHandler inner;
    private final ProcessedEventStore store;

    //creates the decorator.
    public DeduplicatingSignalHandler(SignalHandler inner, ProcessedEventStore store){
        this.inner= Objects.requireNonNull(inner, "inner");
        this.store= Objects.requireNonNull(store, "store");
    }
    @Override
    public void handle(SignalMessage message){
        if(alreadyProcessed(message)){
            log.debug(MESSAGE_DUPLICATE);
            return;
        }
        inner.handle(message);
        try{
            store.markProcessed(message);
        }catch (RuntimeException ex){
            log.warn(MESSAGE_MARK_FAILED, ex.getClass().getSimpleName());
        }
    }
    private boolean alreadyProcessed(SignalMessage message){
        try{
            return store.isProcessed(message);
        }catch(RuntimeException ex){
            log.warn(MESSAGE_CHECK_FAILED, ex.getClass().getSimpleName());
            return false;
        }
    }
}
