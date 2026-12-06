package com.trustguard.infrastructure.messaging;

import java.io.IOException;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.AmqpAuthenticationException;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpIOException;
import org.springframework.amqp.AmqpResourceNotAvailableException;
import org.springframework.amqp.AmqpTimeoutException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import com.trustguard.infrastructure.messaging.OutboxPollerRepository.Outcome;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.OutboxRow;
import com.trustguard.infrastructure.messaging.OutboxPublisher.Result;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** B-011b AC 2 and 5 (Rulings 147 as amended, 150, 153, 154): the outcome mapping and the bounded send. */
class OutboxPublisherTest {

    private static final String PAYLOAD_SECRET = "SECRET-PAYLOAD-TEXT";
    private static final String CREDENTIAL = "password=hunter2";
    private static final String SEND_THREAD_PREFIX = "outbox-send-";
    private static final Duration WAIT = Duration.ofMillis(200);
    private static final Duration SHORT_WAIT = Duration.ofMillis(300);
    /** Generous slack for slow CI: the contract is wait plus 250 ms, the test allows two more seconds. */
    private static final Duration CI_SLACK = Duration.ofSeconds(2);
    private static final Duration LONG_WAIT = Duration.ofSeconds(10);

    private final RabbitTemplate template = mock(RabbitTemplate.class);
    private final CountDownLatch release = new CountDownLatch(1);
    private OutboxPublisher publisher;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void createPublisherAndCaptureLogs() {
        publisher = new OutboxPublisher(template);
        logs = RabbitTestSupport.capture(OutboxPublisher.class);
    }

    @AfterEach
    void releaseEverything() {
        release.countDown();
        publisher.destroy();
        RabbitTestSupport.release(OutboxPublisher.class, logs);
    }

    static Stream<Arguments> connectionProblems() {
        Supplier<RuntimeException> connect = () -> new AmqpConnectException(new IOException(CREDENTIAL));
        Supplier<RuntimeException> io = () -> new AmqpIOException(new IOException(CREDENTIAL));
        Supplier<RuntimeException> auth = () -> new AmqpAuthenticationException(new RuntimeException(CREDENTIAL));
        Supplier<RuntimeException> timeout = () -> new AmqpTimeoutException(CREDENTIAL);
        Supplier<RuntimeException> unavailable = () -> new AmqpResourceNotAvailableException(CREDENTIAL);
        return Stream.of(Arguments.of(connect, "AmqpConnectException"), Arguments.of(io, "AmqpIOException"),
                Arguments.of(auth, "AmqpAuthenticationException"),
                Arguments.of(timeout, "AmqpTimeoutException"),
                Arguments.of(unavailable, "AmqpResourceNotAvailableException"));
    }

    private static OutboxRow row(String payload) {
        return new OutboxRow(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), payload, 0);
    }

    private static String login() {
        return "{\"eventType\":\"LOGIN\",\"note\":\"" + PAYLOAD_SECRET + "\"}";
    }

    private void confirmWith(boolean ack) {
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(ack, null));
            return null;
        }).when(template).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
    }

    /** The first send blocks and ignores interrupts, like a socket write; every send then confirms. */
    private AtomicInteger blockTheFirstSend() {
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                awaitIgnoringInterrupts(release);
            }
            CorrelationData correlation = invocation.getArgument(3);
            correlation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(template).send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));
        return calls;
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        boolean interrupted = false;
        while (latch.getCount() > 0) {
            try {
                latch.await();
            } catch (InterruptedException ex) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private String allLogText() {
        return String.join("\n", logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList());
    }

    private static Set<Thread> liveSendThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().startsWith(SEND_THREAD_PREFIX) && thread.isAlive())
                .collect(Collectors.toSet());
    }

    @Test
    @DisplayName("a confirm ack that was not returned is PUBLISHED")
    void anAckIsPublished() {
        confirmWith(true);

        Result result = publisher.publish(row(login()), WAIT);

        assertThat(result.outcome()).isEqualTo(Outcome.PUBLISHED);
        assertThat(result.errorClassName()).isEmpty();
    }

    @Test
    @DisplayName("a nack is RETRY")
    void aNackIsRetry() {
        confirmWith(false);

        assertThat(publisher.publish(row(login()), WAIT).outcome()).isEqualTo(Outcome.RETRY);
    }

    @Test
    @DisplayName("no confirm within the wait (200 ms here) is RETRY, and the wait is honoured")
    void aConfirmTimeoutIsRetry() {
        long started = System.nanoTime();

        Result result = publisher.publish(row(login()), WAIT);

        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
        assertThat(result.outcome()).isEqualTo(Outcome.RETRY);
        assertThat(elapsed).isGreaterThanOrEqualTo(WAIT.minusMillis(50))
                .isLessThan(WAIT.plus(OutboxPublisher.RETURN_GRACE).plus(CI_SLACK));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("connectionProblems")
    @DisplayName("a connection, IO, authentication, timeout or resource failure is BROKER_UNAVAILABLE with the "
            + "class name, and the log shows no credential")
    void connectionProblemsMeanTheBrokerIsUnavailable(Supplier<RuntimeException> problem, String className) {
        doThrow(problem.get()).when(template)
                .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        Result result = publisher.publish(row(login()), LONG_WAIT);

        assertThat(result.outcome()).isEqualTo(Outcome.BROKER_UNAVAILABLE);
        assertThat(result.errorClassName()).isEqualTo(className);
        assertThat(allLogText()).doesNotContain("hunter2").doesNotContain(PAYLOAD_SECRET);
    }

    @Test
    @DisplayName("any other AmqpException is RETRY, and the log shows neither its message nor the payload")
    void anotherAmqpExceptionIsRetry() {
        doThrow(new AmqpException(CREDENTIAL)).when(template)
                .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        Result result = publisher.publish(row(login()), LONG_WAIT);

        assertThat(result.outcome()).isEqualTo(Outcome.RETRY);
        assertThat(allLogText()).doesNotContain("hunter2").doesNotContain(PAYLOAD_SECRET);
    }

    @Test
    @DisplayName("an unexpected RuntimeException from the send propagates, so the batch rolls back")
    void anUnexpectedExceptionPropagates() {
        doThrow(new IllegalStateException("boom")).when(template)
                .send(anyString(), anyString(), any(Message.class), any(CorrelationData.class));

        assertThatThrownBy(() -> publisher.publish(row(login()), LONG_WAIT))
                .isInstanceOf(IllegalStateException.class).hasMessage("boom");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"{}", "{\"eventType\":\"NOPE\"}", "{\"eventType\":5}", "{\"eventType\":null}",
            "not json", "[]", "\"LOGIN\""})
    @DisplayName("a missing or unknown event type is RETRY and nothing is sent")
    void anUnusableEventTypeIsRetry(String payload) {
        Result result = publisher.publish(row(payload), WAIT);

        assertThat(result.outcome()).isEqualTo(Outcome.RETRY);
        verifyNoInteractions(template);
    }

    // ---------- Ruling 154: the send is bounded ----------

    @Test
    @DisplayName("a send that blocks gives BROKER_UNAVAILABLE SendTimeout within the wait plus the grace")
    void aBlockingSendTimesOut() {
        blockTheFirstSend();
        long started = System.nanoTime();

        Result result = publisher.publish(row(login()), SHORT_WAIT);

        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
        assertThat(result.outcome()).isEqualTo(Outcome.BROKER_UNAVAILABLE);
        assertThat(result.errorClassName()).isEqualTo(OutboxPublisher.SEND_TIMEOUT);
        assertThat(elapsed).isGreaterThanOrEqualTo(SHORT_WAIT.minusMillis(50))
                .isLessThan(SHORT_WAIT.plus(OutboxPublisher.RETURN_GRACE).plus(CI_SLACK));
    }

    @Test
    @DisplayName("while that send still blocks, the next publish answers SendBlocked at once and sends nothing")
    void aSecondPublishWhileBlockedIsRefusedAtOnce() {
        AtomicInteger calls = blockTheFirstSend();
        publisher.publish(row(login()), SHORT_WAIT);
        long started = System.nanoTime();

        Result second = publisher.publish(row(login()), LONG_WAIT);

        Duration elapsed = Duration.ofNanos(System.nanoTime() - started);
        assertThat(second.outcome()).isEqualTo(Outcome.BROKER_UNAVAILABLE);
        assertThat(second.errorClassName()).isEqualTo(OutboxPublisher.SEND_BLOCKED);
        assertThat(elapsed).isLessThan(CI_SLACK);
        assertThat(calls).hasValue(1);
    }

    @Test
    @DisplayName("after the blocked send ends, the next publish works and is PUBLISHED")
    void publishingWorksAgainAfterTheBlockedSendEnds() throws Exception {
        AtomicInteger calls = blockTheFirstSend();
        publisher.publish(row(login()), SHORT_WAIT);

        release.countDown();

        boolean published = RabbitTestSupport.waitFor(
                () -> publisher.publish(row(login()), LONG_WAIT).outcome() == Outcome.PUBLISHED, LONG_WAIT);
        assertThat(published).isTrue();
        assertThat(calls.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    @DisplayName("destroying the publisher stops its send thread, and a later publish is BROKER_UNAVAILABLE")
    void destroyingStopsTheSendThread() throws Exception {
        confirmWith(true);
        Set<Thread> before = liveSendThreads();
        OutboxPublisher own = new OutboxPublisher(template);
        assertThat(own.publish(row(login()), LONG_WAIT).outcome()).isEqualTo(Outcome.PUBLISHED);
        Set<Thread> mine = liveSendThreads();
        mine.removeAll(before);
        assertThat(mine).as("the publisher started a send thread").hasSize(1);

        own.destroy();

        assertThat(RabbitTestSupport.waitFor(() -> mine.stream().noneMatch(Thread::isAlive), LONG_WAIT)).isTrue();
        assertThat(own.publish(row(login()), WAIT).outcome()).isEqualTo(Outcome.BROKER_UNAVAILABLE);
    }
}