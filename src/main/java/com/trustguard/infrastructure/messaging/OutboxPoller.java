package com.trustguard.infrastructure.messaging;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.trustguard.infrastructure.messaging.OutboxPollerRepository.BatchResult;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.FailedRow;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.OutboxRow;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.Outcome;
import com.trustguard.infrastructure.messaging.OutboxPublisher.Result;
import com.trustguard.shared.enums.ErrorCode;

/**
 * Runs one outbox batch per cycle (Rule 3.3, Rulings 148, 149 and 153). It uses a fixed delay, never a fixed rate.
 * The poller is only created when trustguard.outbox.poller.enabled is true (the default); the test properties turn
 * it off so no existing context starts one.
 *
 * <p>The batch deadline is decided in one place, {@link #handle}: once it has passed, the handler answers
 * BROKER_UNAVAILABLE for the remaining rows and remembers that the poller itself stopped the batch, which keeps
 * that stop out of the backoff. Every other publish gets the remaining time, capped at the confirm timeout.
 * When the broker is unreachable (not because of the deadline), or the batch throws, the poller skips cycles: its
 * delay doubles up to the configured maximum and resets after the next batch that does not fail that way. This is
 * not a row retry (Ruling 135). A BROKER_UNAVAILABLE caused by an exception is logged once per cycle at WARN with
 * the exception class name only (Rule 14.7), so a permanent misconfiguration cannot hide behind quiet cycles.
 * A row that became FAILED is logged at ERROR with the tenant id, the event id and OUTBOX_PUBLISH_FAILED only.
 * The scheduler never dies: nothing escapes {@link #poll}.
 */
@Component
@ConditionalOnProperty(prefix = "trustguard.outbox.poller", name = "enabled", havingValue = "true",
        matchIfMissing = true)
public class OutboxPoller {

    private static final Logger log = LoggerFactory.getLogger(OutboxPoller.class);
    private static final String MESSAGE_UNAVAILABLE =
            "RabbitMQ is unavailable; the outbox poller skips cycles. exception={}";
    private static final String MESSAGE_BATCH_FAILED = "The outbox batch failed and was rolled back. exception={}";
    private static final String MESSAGE_ROW_FAILED = "Outbox row failed permanently. code={} tenantId={} eventId={}";
    private static final String NO_EXCEPTION = "none";
    private static final int BACKOFF_FACTOR = 2;
    private static final Duration MIN_REMAINING = Duration.ofMillis(1);

    /** The poll delay while the broker is unreachable, and the earliest next cycle. */
    private record BackoffState(Duration delay, Instant nextAllowedAt) {
    }

    /** What one batch learned; used on the thread that runs the batch only. */
    private static final class BatchWatch {
        private boolean deadlineReached;
        private String errorClass = NO_EXCEPTION;
    }

    private final OutboxPollerRepository repository;
    private final OutboxPublisher publisher;
    private final OutboxPollerProperties properties;
    private final Clock clock;
    private final AtomicReference<BackoffState> backoff;

    /**
     * Creates the poller.
     *
     * @param repository the claim repository
     * @param publisher  the broker publisher
     * @param properties the delays and deadlines
     * @param clock      the time source
     */
    public OutboxPoller(OutboxPollerRepository repository, OutboxPublisher publisher,
                        OutboxPollerProperties properties, Clock clock) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.backoff = new AtomicReference<>(new BackoffState(properties.pollDelay(), Instant.EPOCH));
    }

    /** Runs one cycle, unless the poller is skipping cycles because the broker was unreachable. */
    @Scheduled(fixedDelayString = "${trustguard.outbox.poller.poll-delay}")
    public void poll() {
        Instant started = clock.instant();
        if (started.isBefore(backoff.get().nextAllowedAt())) {
            return;
        }
        Instant deadline = started.plus(properties.batchDeadline());
        BatchWatch watch = new BatchWatch();
        try {
            BatchResult result = repository.processBatch(row -> handle(row, deadline, watch));
            for (FailedRow failed : result.failedRows()) {
                log.error(MESSAGE_ROW_FAILED, ErrorCode.OUTBOX_PUBLISH_FAILED.name(), failed.tenantId(),
                        failed.eventId());
            }
            if (result.brokerUnavailable() && !watch.deadlineReached) {
                log.warn(MESSAGE_UNAVAILABLE, watch.errorClass);
                applyBackoff();
            } else {
                resetBackoff();
            }
        } catch (RuntimeException ex) {
            log.error(MESSAGE_BATCH_FAILED, ex.getClass().getSimpleName());
            applyBackoff();
        }
    }

    // The only place that decides the batch deadline (Ruling 153, D2).
    private Outcome handle(OutboxRow row, Instant deadline, BatchWatch watch) {
        Duration remaining = Duration.between(clock.instant(), deadline);
        if (remaining.compareTo(MIN_REMAINING) < 0) {
            watch.deadlineReached = true;
            return Outcome.BROKER_UNAVAILABLE;
        }
        Duration wait = remaining.compareTo(properties.confirmTimeout()) < 0 ? remaining
                : properties.confirmTimeout();
        Result result = publisher.publish(row, wait);
        if (result.outcome() == Outcome.BROKER_UNAVAILABLE) {
            watch.errorClass = result.errorClassName().isEmpty() ? NO_EXCEPTION : result.errorClassName();
        }
        return result.outcome();
    }

    private void applyBackoff() {
        Duration doubled = backoff.get().delay().multipliedBy(BACKOFF_FACTOR);
        Duration next = doubled.compareTo(properties.maxPollBackoff()) > 0 ? properties.maxPollBackoff() : doubled;
        backoff.set(new BackoffState(next, clock.instant().plus(next)));
    }

    private void resetBackoff() {
        backoff.set(new BackoffState(properties.pollDelay(), Instant.EPOCH));
    }
}