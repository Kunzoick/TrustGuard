package com.trustguard.infrastructure.messaging;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.trustguard.infrastructure.messaging.OutboxPollerRepository.BatchResult;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.FailedRow;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.Outcome;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.OutboxRow;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.RowHandler;
import com.trustguard.infrastructure.messaging.OutboxPublisher.Result;
import com.trustguard.infrastructure.messaging.RabbitTestSupport.MutableClock;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** B-011b AC 3 and 5 (Rulings 148, 153): backoff, deadline, exceptions and logging, with an injected clock. */
class OutboxPollerTest {

    private static final Duration POLL = Duration.ofSeconds(1);
    private static final Duration CONFIRM = Duration.ofSeconds(5);
    private static final Duration DEADLINE = Duration.ofSeconds(20);
    private static final Duration MAX_BACKOFF = Duration.ofSeconds(4);
    private static final String CREDENTIAL = "password=hunter2";
    private static final OutboxRow ROW = new OutboxRow(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
            "{\"eventType\":\"LOGIN\",\"note\":\"SECRET-PAYLOAD-TEXT\"}", 0);

    private final OutboxPollerRepository repository = mock(OutboxPollerRepository.class);
    private final OutboxPublisher publisher = mock(OutboxPublisher.class);
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-02T12:00:00Z"));
    private final OutboxPoller poller = new OutboxPoller(repository, publisher,
            new OutboxPollerProperties(POLL, CONFIRM, DEADLINE, MAX_BACKOFF), clock);
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void captureLogs() {
        logs = RabbitTestSupport.capture(OutboxPoller.class);
    }

    @AfterEach
    void releaseLogs() {
        RabbitTestSupport.release(OutboxPoller.class, logs);
    }

    private static BatchResult result(boolean brokerUnavailable, List<FailedRow> failed) {
        return BatchResult.builder().claimed(1).brokerUnavailable(brokerUnavailable).failedRows(failed).build();
    }

    /** A batch of one row: the handler decides, and the result mirrors its outcome. */
    private void oneRowBatches() {
        when(repository.processBatch(any(RowHandler.class))).thenAnswer(invocation -> {
            RowHandler handler = invocation.getArgument(0);
            Outcome outcome = handler.handle(ROW);
            return result(outcome == Outcome.BROKER_UNAVAILABLE, List.of());
        });
    }

    private void publisherAnswers(Outcome outcome, String errorClass) {
        when(publisher.publish(any(OutboxRow.class), any(Duration.class))).thenReturn(new Result(outcome,
                errorClass));
    }

    @Test
    @DisplayName("a batch that works runs every cycle, with no skipped cycle")
    void successfulBatchesRunEveryCycle() {
        oneRowBatches();
        publisherAnswers(Outcome.PUBLISHED, "");

        poller.poll();
        poller.poll();

        verify(repository, times(2)).processBatch(any(RowHandler.class));
    }

    @Test
    @DisplayName("an unavailable broker makes the poller skip cycles until the doubled delay has passed")
    void anUnavailableBrokerSkipsCycles() {
        oneRowBatches();
        publisherAnswers(Outcome.BROKER_UNAVAILABLE, "AmqpConnectException");

        poller.poll();
        poller.poll();
        clock.advance(Duration.ofSeconds(1));
        poller.poll();
        verify(repository, times(1)).processBatch(any(RowHandler.class));

        clock.advance(Duration.ofSeconds(1));
        poller.poll();
        verify(repository, times(2)).processBatch(any(RowHandler.class));
    }

    @Test
    @DisplayName("the skip doubles 2 s, 4 s and stays at the 4 s cap")
    void theBackoffDoublesUpToTheCap() {
        oneRowBatches();
        publisherAnswers(Outcome.BROKER_UNAVAILABLE, "AmqpConnectException");
        long[] waits = {2000, 4000, 4000};
        int expectedBatches = 0;

        for (long waitMillis : waits) {
            poller.poll();
            expectedBatches++;
            clock.advance(Duration.ofMillis(waitMillis - 1));
            poller.poll();
            verify(repository, times(expectedBatches)).processBatch(any(RowHandler.class));
            clock.advance(Duration.ofMillis(1));
        }
    }

    @Test
    @DisplayName("one batch that does not fail resets the backoff")
    void aGoodBatchResetsTheBackoff() {
        oneRowBatches();
        publisherAnswers(Outcome.BROKER_UNAVAILABLE, "AmqpConnectException");
        poller.poll();
        clock.advance(Duration.ofSeconds(2));
        publisherAnswers(Outcome.PUBLISHED, "");
        poller.poll();

        poller.poll();

        verify(repository, times(3)).processBatch(any(RowHandler.class));
    }

    @Test
    @DisplayName("an exception-caused BROKER_UNAVAILABLE logs one WARN per cycle with the class name only")
    void anUnavailableBrokerLogsTheClassName() {
        oneRowBatches();
        publisherAnswers(Outcome.BROKER_UNAVAILABLE, "AmqpAuthenticationException");

        poller.poll();

        List<String> warnings = RabbitTestSupport.messages(logs, Level.WARN);
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0)).contains("AmqpAuthenticationException").doesNotContain("hunter2");
    }

    @Test
    @DisplayName("a batch past its deadline stops without poller backoff, without a warning, and without publishing")
    void theDeadlineDoesNotTriggerTheBackoff() {
        when(repository.processBatch(any(RowHandler.class))).thenAnswer(invocation -> {
            RowHandler handler = invocation.getArgument(0);
            handler.handle(ROW);
            Outcome second = handler.handle(ROW);
            return result(second == Outcome.BROKER_UNAVAILABLE, List.of());
        });
        when(publisher.publish(any(OutboxRow.class), any(Duration.class))).thenAnswer(invocation -> {
            clock.advance(DEADLINE.plusSeconds(1));
            return new Result(Outcome.PUBLISHED, "");
        });

        poller.poll();
        poller.poll();

        verify(publisher, times(2)).publish(any(OutboxRow.class), any(Duration.class));
        verify(repository, times(2)).processBatch(any(RowHandler.class));
        assertThat(RabbitTestSupport.messages(logs, Level.WARN)).isEmpty();
    }

    @Test
    @DisplayName("the publisher gets the remaining time capped at the confirm timeout")
    void thePublisherWaitIsCapped() {
        List<Duration> waits = new ArrayList<>();
        when(repository.processBatch(any(RowHandler.class))).thenAnswer(invocation -> {
            RowHandler handler = invocation.getArgument(0);
            handler.handle(ROW);
            handler.handle(ROW);
            return result(false, List.of());
        });
        when(publisher.publish(any(OutboxRow.class), any(Duration.class))).thenAnswer(invocation -> {
            waits.add(invocation.getArgument(1));
            clock.advance(Duration.ofSeconds(17));
            return new Result(Outcome.PUBLISHED, "");
        });

        poller.poll();

        assertThat(waits).containsExactly(CONFIRM, Duration.ofSeconds(3));
    }

    @Test
    @DisplayName("an exception from the batch never escapes, logs the class name only, and backs off")
    void aBatchExceptionIsContained() {
        when(repository.processBatch(any(RowHandler.class))).thenThrow(new IllegalStateException(CREDENTIAL));

        poller.poll();
        poller.poll();

        verify(repository, times(1)).processBatch(any(RowHandler.class));
        List<String> errors = RabbitTestSupport.messages(logs, Level.ERROR);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).contains("IllegalStateException").doesNotContain("hunter2");
    }

    @Test
    @DisplayName("a row that became FAILED is logged at ERROR with ids and the code only")
    void failedRowsAreLoggedWithIdsOnly() {
        UUID tenant = UUID.randomUUID();
        UUID event = UUID.randomUUID();
        when(repository.processBatch(any(RowHandler.class))).thenReturn(result(false,
                List.of(new FailedRow(tenant, event))));

        poller.poll();

        verify(repository, times(1)).processBatch(any(RowHandler.class));
        List<String> errors = RabbitTestSupport.messages(logs, Level.ERROR);
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0)).contains("OUTBOX_PUBLISH_FAILED").contains(tenant.toString())
                .contains(event.toString()).doesNotContain("SECRET-PAYLOAD-TEXT");
    }
}