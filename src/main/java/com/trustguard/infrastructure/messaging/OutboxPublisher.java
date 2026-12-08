package com.trustguard.infrastructure.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpAuthenticationException;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpIOException;
import org.springframework.amqp.AmqpResourceNotAvailableException;
import org.springframework.amqp.AmqpTimeoutException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import com.trustguard.infrastructure.messaging.OutboxPollerRepository.OutboxRow;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.Outcome;
import com.trustguard.shared.enums.EventType;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Publishes one claimed outbox row and maps what happened to an {@link Outcome} (Rulings 147, 150, 151, 153 and
 * 154). One message per row, with a CorrelationData and its future, so a row is PUBLISHED only after the broker
 * confirms it. Confirm ack and not returned is PUBLISHED. A nack, a returned (unroutable) message, no confirm
 * within the wait, an unusable event type, or an AmqpException that is not a connectivity problem is RETRY (one
 * failed attempt, Ruling 135). A connection, IO, authentication, timeout or resource-not-available failure, an
 * interrupted wait, a send that does not return in time or a send still blocked from before is BROKER_UNAVAILABLE:
 * these belong to the connection, not to the row, and must not drive rows to FAILED.
 *
 * <p>Ruling 154, Rule 9.8: {@link #publish} returns within maxWait plus {@link #RETURN_GRACE} in every case. The
 * send runs on a single daemon thread owned by this bean ("outbox-send-"), because a send can block (a broker
 * resource alarm, a black-holed connection). A send that has not returned within maxWait gives BROKER_UNAVAILABLE
 * with the fixed text {@link #SEND_TIMEOUT}; the attempt is abandoned and its thread interrupted. While that send
 * still runs, publish answers {@link #SEND_BLOCKED} at once and submits nothing, so nothing queues up. A message
 * that was in fact written may still reach the queue and its row is then sent again: at-least-once, consumers
 * dedupe on eventId. The row stays untouched (Ruling 135).
 *
 * <p>The routing key is "signals." plus the lower-case eventType read from the payload. The body is the payload
 * text as UTF-8 bytes (Ruling 137), persistent, application/json, with messageId and correlationId equal to the
 * event id; the tenant id is in the body only. Logs carry fixed messages and exception class names, never the
 * payload, an exception message or a credential (Rule 14.7); an unavailable broker is logged at DEBUG here
 * because the poller logs it once per cycle at WARN. The batch deadline is decided by the poller, not here.
 */
@Component
public class OutboxPublisher implements DisposableBean {

    /**
     * What one publish attempt did.
     *
     * @param outcome        the outcome for the row
     * @param errorClassName the simple class name of the exception behind BROKER_UNAVAILABLE, or one of the fixed
     *                       texts {@link #SEND_TIMEOUT} and {@link #SEND_BLOCKED}, otherwise empty
     */
    public record Result(Outcome outcome, String errorClassName) {
    }

    /** The one operation used from the template. */
    @FunctionalInterface
    private interface Sender {
        void send(String exchange, String routingKey, Message message, CorrelationData correlationData);
    }

    /**
     * One send on the send thread. The lock makes the interrupt of an abandoned attempt safe: it is delivered only
     * while the send is running, so it can never hit the next task of the same thread.
     */
    private static final class Attempt {
        private boolean abandoned;
        private boolean finished;
        private Thread thread;

        synchronized boolean begin() {
            if (abandoned) {
                return false;
            }
            thread = Thread.currentThread();
            return true;
        }

        synchronized void finish() {
            finished = true;
            thread = null;
        }

        synchronized void abandon() {
            abandoned = true;
            if (!finished && thread != null) {
                thread.interrupt();
            }
        }
    }

    /** The longest time {@link #publish} may overrun its maxWait (Ruling 154). */
    public static final Duration RETURN_GRACE = Duration.ofMillis(250);
    /** errorClassName when the send did not return within the wait. */
    public static final String SEND_TIMEOUT = "SendTimeout";
    /** errorClassName when an earlier abandoned send is still running. */
    public static final String SEND_BLOCKED = "SendBlocked";

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private static final String KEY_EVENT_TYPE = "eventType";
    private static final String NO_ROUTING_KEY = "";
    private static final String NO_ERROR = "";
    private static final String INTERRUPTED = "InterruptedException";
    private static final String THREAD_PREFIX = "outbox-send-";
    private static final Duration STOP_WAIT = Duration.ofSeconds(2);
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger();
    private static final JsonMapper PAYLOAD_MAPPER = JsonMapper.builder().build();
    private static final Set<String> EVENT_TYPE_NAMES = Arrays.stream(EventType.values()).map(Enum::name)
            .collect(Collectors.toUnmodifiableSet());
    private static final String MESSAGE_BAD_EVENT_TYPE = "Outbox payload has no usable event type.";
    private static final String MESSAGE_ATTEMPT_FAILED = "Outbox publish attempt failed. reason={}";
    private static final String MESSAGE_BROKER_UNAVAILABLE =
            "Outbox publish found the broker unavailable. exception={}";
    private static final String MESSAGE_LATE_INTERRUPT = "A late interrupt was cleared on the outbox send thread.";
    private static final String MESSAGE_STOP_TIMEOUT = "The outbox send thread did not stop in time.";
    private static final String MESSAGE_UNEXPECTED = "The outbox send failed in an unexpected way.";
    private static final String REASON_NACK = "NACK";
    private static final String REASON_RETURNED = "RETURNED";
    private static final String REASON_TIMEOUT = "TIMEOUT";
    private static final String REASON_CONFIRM_ERROR = "CONFIRM_ERROR";

    private final Sender sender;
    private final ExecutorService sendExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, THREAD_PREFIX + THREAD_COUNTER.incrementAndGet());
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean sendInFlight = new AtomicBoolean();

    /**
     * Creates the publisher.
     *
     * @param template the outbox template; only its send operation is kept
     */
    public OutboxPublisher(@Qualifier("outboxRabbitTemplate") RabbitTemplate template) {
        Objects.requireNonNull(template, "template");
        this.sender = template::send;
    }

    /**
     * Publishes one row and waits for the broker's confirm, all within maxWait (plus {@link #RETURN_GRACE}).
     *
     * @param row     the claimed row
     * @param maxWait the longest time for the send and the confirm together, already capped by the poller
     * @return the outcome and, for BROKER_UNAVAILABLE, the exception class name or a fixed text
     */
    public Result publish(OutboxRow row, Duration maxWait) {
        String routingKey = routingKeyOf(row.payloadJson());
        if (routingKey.isEmpty()) {
            log.warn(MESSAGE_BAD_EVENT_TYPE);
            return new Result(Outcome.RETRY, NO_ERROR);
        }
        if (!sendInFlight.compareAndSet(false, true)) {
            return unavailable(SEND_BLOCKED);
        }
        String eventId = row.eventId().toString();
        Message message = MessageBuilder.withBody(row.payloadJson().getBytes(StandardCharsets.UTF_8))
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setMessageId(eventId)
                .setCorrelationId(eventId)
                .build();
        CorrelationData correlation = new CorrelationData(eventId);
        long startedNanos = System.nanoTime();
        Attempt attempt = new Attempt();
        CompletableFuture<Void> sent = new CompletableFuture<>();
        try {
            sendExecutor.execute(() -> runSend(attempt, sent, routingKey, message, correlation));
        } catch (RejectedExecutionException ex) {
            sendInFlight.set(false);
            return unavailable(ex.getClass().getSimpleName());
        }
        try {
            sent.get(maxWait.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException ex) {
            attempt.abandon();
            return unavailable(SEND_TIMEOUT);
        } catch (ExecutionException ex) {
            return resultOfFailure(ex.getCause());
        } catch (InterruptedException ex) {
            attempt.abandon();
            Thread.currentThread().interrupt();
            return unavailable(INTERRUPTED);
        }
        long leftNanos = Math.max(0L, maxWait.toNanos() - (System.nanoTime() - startedNanos));
        return awaitConfirm(correlation, Duration.ofNanos(leftNanos));
    }

    /** Stops the send thread when the application context closes. */
    @Override
    public void destroy() {
        sendExecutor.shutdownNow();
        try {
            if (!sendExecutor.awaitTermination(STOP_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn(MESSAGE_STOP_TIMEOUT);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    // Runs on the send thread. The in-flight flag is cleared here, so an abandoned send keeps blocking new ones
    // exactly as long as it really runs.
    private void runSend(Attempt attempt, CompletableFuture<Void> sent, String routingKey, Message message,
                         CorrelationData correlation) {
        try {
            if (attempt.begin()) {
                sender.send(RabbitTopologyConfig.SIGNALS_EXCHANGE, routingKey, message, correlation);
                sent.complete(null);
            }
        } catch (RuntimeException ex) {
            sent.completeExceptionally(ex);
        } finally {
            attempt.finish();
            sendInFlight.set(false);
            if (Thread.interrupted()) {
                log.debug(MESSAGE_LATE_INTERRUPT);
            }
        }
    }

    private Result awaitConfirm(CorrelationData correlation, Duration left) {
        try {
            CorrelationData.Confirm confirm = correlation.getFuture().get(left.toNanos(), TimeUnit.NANOSECONDS);
            if (!confirm.ack()) {
                return retry(REASON_NACK);
            }
            if (correlation.getReturned() != null) {
                return retry(REASON_RETURNED);
            }
            return new Result(Outcome.PUBLISHED, NO_ERROR);
        } catch (TimeoutException ex) {
            return retry(REASON_TIMEOUT);
        } catch (ExecutionException ex) {
            return retry(REASON_CONFIRM_ERROR);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return unavailable(INTERRUPTED);
        }
    }

    private static Result resultOfFailure(Throwable cause) {
        if (isBrokerProblem(cause)) {
            return unavailable(cause.getClass().getSimpleName());
        }
        if (cause instanceof AmqpException) {
            return retry(cause.getClass().getSimpleName());
        }
        if (cause instanceof RuntimeException runtime) {
            throw runtime;
        }
        throw new IllegalStateException(MESSAGE_UNEXPECTED, cause);
    }

    // Ruling 147 as amended: connectivity symptoms belong to the connection, not to the row.
    private static boolean isBrokerProblem(Throwable ex) {
        return ex instanceof AmqpAuthenticationException || ex instanceof AmqpConnectException
                || ex instanceof AmqpIOException || ex instanceof AmqpTimeoutException
                || ex instanceof AmqpResourceNotAvailableException;
    }

    private static Result retry(String reason) {
        log.warn(MESSAGE_ATTEMPT_FAILED, reason);
        return new Result(Outcome.RETRY, NO_ERROR);
    }

    private static Result unavailable(String exceptionClassName) {
        log.debug(MESSAGE_BROKER_UNAVAILABLE, exceptionClassName);
        return new Result(Outcome.BROKER_UNAVAILABLE, exceptionClassName);
    }

    // Ruling 150: "signals." + the lower-case eventType, only for a known EventType name; empty otherwise.
    private static String routingKeyOf(String payloadJson) {
        try {
            Object parsed = PAYLOAD_MAPPER.readValue(payloadJson, Object.class);
            if (parsed instanceof Map<?, ?> fields && fields.get(KEY_EVENT_TYPE) instanceof String name
                    && EVENT_TYPE_NAMES.contains(name)) {
                return RabbitTopologyConfig.ROUTING_KEY_PREFIX + name.toLowerCase(Locale.ROOT);
            }
            return NO_ROUTING_KEY;
        } catch (JacksonException ex) {
            return NO_ROUTING_KEY;
        }
    }
}