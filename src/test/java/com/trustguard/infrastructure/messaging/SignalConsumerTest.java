package com.trustguard.infrastructure.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;

import com.rabbitmq.client.Channel;
import com.trustguard.shared.error.SignalHandlingException;
import com.trustguard.shared.messaging.SignalHandler;
import com.trustguard.shared.messaging.SignalMessage;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** B-011c AC 2 (Rulings 158, 163, 164): the ack and reject mapping and the input bounds, with the channel mocked. */
class SignalConsumerTest {

    private static final long TAG = 7;
    private static final String SECRET = "SECRET-PAYLOAD-TEXT";
    private static final String EXCEPTION_SECRET = "boom-secret-text";
    private static final String TENANT = UUID.randomUUID().toString();
    private static final int NESTING_LEVELS = 4000;

    private final Channel channel = mock(Channel.class);
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void captureLogs() {
        logs = RabbitTestSupport.capture(SignalConsumer.class);
    }

    @AfterEach
    void releaseLogs() {
        RabbitTestSupport.release(SignalConsumer.class, logs);
    }

    private static ConsumerProperties properties(int attempts) {
        return new ConsumerProperties(true, attempts, Duration.ofMillis(1), Duration.ofSeconds(5));
    }

    private static String body(String eventId, String tenantId, String type) {
        return "{\"schemaVersion\":1,\"eventId\":\"" + eventId + "\",\"tenantId\":\"" + tenantId
                + "\",\"eventType\":\"" + type + "\",\"note\":\"" + SECRET + "\"}";
    }

    private static Message message(String body, String messageId) {
        MessageProperties properties = new MessageProperties();
        properties.setDeliveryTag(TAG);
        properties.setMessageId(messageId);
        return new Message(body.getBytes(StandardCharsets.UTF_8), properties);
    }

    private static Message valid(String eventId) {
        return message(body(eventId, TENANT, "LOGIN"), eventId);
    }

    /** A valid body of exactly the given number of bytes (ASCII only). */
    private static String paddedTo(int bytes, String eventId) {
        String head = "{\"eventId\":\"" + eventId + "\",\"tenantId\":\"" + TENANT
                + "\",\"eventType\":\"LOGIN\",\"pad\":\"";
        String tail = "\"}";
        String padded = head + "a".repeat(bytes - head.length() - tail.length()) + tail;
        assertThat(padded.getBytes(StandardCharsets.UTF_8)).hasSize(bytes);
        return padded;
    }

    private void verifyRejectedOnce() throws Exception {
        verify(channel).basicReject(TAG, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
        verify(channel, never()).basicReject(anyLong(), eq(true));
    }

    private List<String> errors() {
        return RabbitTestSupport.messages(logs, Level.ERROR);
    }

    @Test
    @DisplayName("a handled message is acked, once, and nothing is logged as an error")
    void aHandledMessageIsAcked() throws Exception {
        List<SignalMessage> seen = new ArrayList<>();
        String eventId = UUID.randomUUID().toString();

        new SignalConsumer(seen::add, properties(3)).onMessage(valid(eventId), channel);

        verify(channel).basicAck(TAG, false);
        verify(channel, never()).basicReject(anyLong(), anyBoolean());
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).eventId().value()).isEqualTo(eventId);
        assertThat(seen.get(0).payloadJson()).contains(SECRET);
        assertThat(errors()).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"not json", "[]", "{}", "\"text\"", "{\"eventId\":5}"})
    @DisplayName("a body that is not a usable signal is rejected without requeue, unread ids, handler never called")
    void aMalformedBodyIsRejected(String malformed) throws Exception {
        AtomicInteger calls = new AtomicInteger();

        new SignalConsumer(m -> calls.incrementAndGet(), properties(3))
                .onMessage(message(malformed, UUID.randomUUID().toString()), channel);

        verifyRejectedOnce();
        assertThat(calls).hasValue(0);
        assertThat(errors()).hasSize(1);
        assertThat(errors().get(0)).contains("MALFORMED").contains("unreadable");
    }

    @Test
    @DisplayName("an unknown event type, a bad tenant id and a bad event id are malformed; readable ids are logged")
    void badFieldsAreMalformed() throws Exception {
        String eventId = UUID.randomUUID().toString();
        SignalConsumer consumer = new SignalConsumer(m -> { }, properties(3));

        consumer.onMessage(message(body(eventId, TENANT, "NOPE"), eventId), channel);

        verifyRejectedOnce();
        assertThat(errors()).hasSize(1);
        assertThat(errors().get(0)).contains("MALFORMED").contains(eventId).contains(TENANT)
                .doesNotContain(SECRET);

        Channel other = mock(Channel.class);
        consumer.onMessage(message(body(eventId, "not-a-uuid", "LOGIN"), eventId), other);
        consumer.onMessage(message(body("not-a-uuid", TENANT, "LOGIN"), eventId), other);
        verify(other, times(2)).basicReject(TAG, false);
    }

    @Test
    @DisplayName("a message id that differs from the body event id, or is missing, is malformed")
    void anIdMismatchIsMalformed() throws Exception {
        String eventId = UUID.randomUUID().toString();
        AtomicInteger calls = new AtomicInteger();
        SignalConsumer consumer = new SignalConsumer(m -> calls.incrementAndGet(), properties(3));

        consumer.onMessage(message(body(eventId, TENANT, "LOGIN"), UUID.randomUUID().toString()), channel);
        consumer.onMessage(message(body(eventId, TENANT, "LOGIN"), null), channel);
        consumer.onMessage(message(body(eventId, TENANT, "LOGIN"), "not-a-uuid"), channel);

        verify(channel, times(3)).basicReject(TAG, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        assertThat(calls).hasValue(0);
    }

    @Test
    @DisplayName("the message id may differ from the body event id only in letter case")
    void idsAreComparedAsUuids() throws Exception {
        String eventId = UUID.randomUUID().toString();
        AtomicInteger calls = new AtomicInteger();

        new SignalConsumer(m -> calls.incrementAndGet(), properties(3))
                .onMessage(message(body(eventId, TENANT, "LOGIN"), eventId.toUpperCase(java.util.Locale.ROOT)),
                        channel);

        verify(channel).basicAck(TAG, false);
        assertThat(calls).hasValue(1);
    }

    @Test
    @DisplayName("two retryable failures then success: three calls, one ack, no reject")
    void retryableFailuresThenSuccess() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        SignalHandler handler = m -> {
            if (calls.incrementAndGet() < 3) {
                throw new SignalHandlingException("try again", true);
            }
        };

        new SignalConsumer(handler, properties(3)).onMessage(valid(UUID.randomUUID().toString()), channel);

        assertThat(calls).hasValue(3);
        verify(channel).basicAck(TAG, false);
        verify(channel, never()).basicReject(anyLong(), anyBoolean());
        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("a retryable failure every time: exactly three attempts, then one reject RETRIES_EXHAUSTED")
    void retriesAreExhausted() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        SignalHandler handler = m -> {
            calls.incrementAndGet();
            throw new SignalHandlingException(EXCEPTION_SECRET, true);
        };

        new SignalConsumer(handler, properties(3)).onMessage(valid(UUID.randomUUID().toString()), channel);

        assertThat(calls).hasValue(3);
        verifyRejectedOnce();
        assertThat(errors()).hasSize(1);
        assertThat(errors().get(0)).contains("RETRIES_EXHAUSTED").doesNotContain(EXCEPTION_SECRET)
                .doesNotContain(SECRET);
    }

    @Test
    @DisplayName("a non-retryable failure is rejected at once after one attempt")
    void aNonRetryableFailureIsRejectedAtOnce() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        SignalHandler handler = m -> {
            calls.incrementAndGet();
            throw new SignalHandlingException(EXCEPTION_SECRET, false);
        };

        new SignalConsumer(handler, properties(3)).onMessage(valid(UUID.randomUUID().toString()), channel);

        assertThat(calls).hasValue(1);
        verifyRejectedOnce();
        assertThat(errors().get(0)).contains("NON_RETRYABLE").doesNotContain(EXCEPTION_SECRET);
    }

    @Test
    @DisplayName("any other exception is rejected at once and its message is never logged")
    void anyOtherExceptionIsRejectedAtOnce() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        SignalHandler handler = m -> {
            calls.incrementAndGet();
            throw new IllegalStateException(EXCEPTION_SECRET);
        };

        new SignalConsumer(handler, properties(3)).onMessage(valid(UUID.randomUUID().toString()), channel);

        assertThat(calls).hasValue(1);
        verifyRejectedOnce();
        assertThat(errors()).hasSize(1);
        assertThat(errors().get(0)).contains("HANDLER_FAILED").doesNotContain(EXCEPTION_SECRET)
                .doesNotContain(SECRET);
    }

    @Test
    @DisplayName("an interrupt during the retry pause leaves the message unacknowledged and unrejected")
    void anInterruptLeavesTheMessageForRedelivery() throws Exception {
        SignalHandler handler = m -> {
            throw new SignalHandlingException("try again", true);
        };
        SignalConsumer consumer = new SignalConsumer(handler,
                new ConsumerProperties(true, 3, Duration.ofSeconds(1), Duration.ofSeconds(5)));
        Thread.currentThread().interrupt();
        try {
            consumer.onMessage(valid(UUID.randomUUID().toString()), channel);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }

        verify(channel, never()).basicAck(anyLong(), anyBoolean());
        verify(channel, never()).basicReject(anyLong(), anyBoolean());
    }

    // ---------- Rulings 163 and 164: input bounds, strict ids, nothing escapes ----------

    @Test
    @DisplayName("a body of exactly the size limit is accepted and handled")
    void aBodyAtTheLimitIsAccepted() throws Exception {
        String eventId = UUID.randomUUID().toString();
        AtomicInteger calls = new AtomicInteger();

        new SignalConsumer(m -> calls.incrementAndGet(), properties(3))
                .onMessage(message(paddedTo(SignalConsumer.MAX_BODY_BYTES, eventId), eventId), channel);

        assertThat(calls).hasValue(1);
        verify(channel).basicAck(TAG, false);
    }

    @Test
    @DisplayName("one byte over the limit is rejected without being decoded: ids unreadable, handler never called")
    void aBodyOverTheLimitIsRejected() throws Exception {
        String eventId = UUID.randomUUID().toString();
        AtomicInteger calls = new AtomicInteger();

        new SignalConsumer(m -> calls.incrementAndGet(), properties(3))
                .onMessage(message(paddedTo(SignalConsumer.MAX_BODY_BYTES + 1, eventId), eventId), channel);

        verifyRejectedOnce();
        assertThat(calls).hasValue(0);
        assertThat(errors()).hasSize(1);
        assertThat(errors().get(0)).contains("MALFORMED").contains("eventId=unreadable").doesNotContain("aaaaaaaa");
    }

    @ParameterizedTest(name = "duplicate {0}")
    @ValueSource(strings = {"eventId", "tenantId", "eventType"})
    @DisplayName("a duplicate eventId, tenantId or eventType key is malformed")
    void aDuplicateKeyIsMalformed(String key) throws Exception {
        String eventId = UUID.randomUUID().toString();
        String text = body(eventId, TENANT, "LOGIN");
        String duplicate = switch (key) {
            case "eventId" -> "\"eventId\":\"" + eventId + "\"";
            case "tenantId" -> "\"tenantId\":\"" + TENANT + "\"";
            default -> "\"eventType\":\"LOGIN\"";
        };
        AtomicInteger calls = new AtomicInteger();

        new SignalConsumer(m -> calls.incrementAndGet(), properties(3))
                .onMessage(message(text.replaceFirst("\\{", "{" + duplicate + ","), eventId), channel);

        verifyRejectedOnce();
        assertThat(calls).hasValue(0);
        assertThat(errors().get(0)).contains("MALFORMED").doesNotContain(SECRET);
    }

    @Test
    @DisplayName("a body nested 4000 levels deep, well under the size limit, is rejected as malformed")
    void deepNestingIsMalformed() throws Exception {
        String nested = "{\"a\":".repeat(NESTING_LEVELS) + "1" + "}".repeat(NESTING_LEVELS);
        assertThat(nested.length()).isLessThan(SignalConsumer.MAX_BODY_BYTES);
        AtomicInteger calls = new AtomicInteger();

        new SignalConsumer(m -> calls.incrementAndGet(), properties(3))
                .onMessage(message(nested, UUID.randomUUID().toString()), channel);

        verifyRejectedOnce();
        assertThat(calls).hasValue(0);
    }

    @ParameterizedTest(name = "tenant id {0}")
    @ValueSource(strings = {"1-1-1-1-1", "", "   ", "not-a-uuid", "00000000-0000-0000-0000-00000000000g"})
    @DisplayName("a tenant id that is not a canonical UUID is rejected, even if the domain type would accept it")
    void aTenantIdThatIsNotACanonicalUuidIsRejected(String tenantId) throws Exception {
        String eventId = UUID.randomUUID().toString();
        AtomicInteger calls = new AtomicInteger();

        new SignalConsumer(m -> calls.incrementAndGet(), properties(3))
                .onMessage(message(body(eventId, tenantId, "LOGIN"), eventId), channel);

        verifyRejectedOnce();
        assertThat(calls).hasValue(0);
        assertThat(errors().get(0)).contains("tenantId=unreadable");
    }

    @Test
    @DisplayName("a shortened event id and a shortened message id are rejected, and onMessage returns normally")
    void shortenedIdsAreRejectedAndNothingEscapes() throws Exception {
        String eventId = UUID.randomUUID().toString();
        SignalConsumer consumer = new SignalConsumer(m -> { }, properties(3));

        consumer.onMessage(message(body("1-1-1-1-1", TENANT, "LOGIN"), "1-1-1-1-1"), channel);
        consumer.onMessage(message(body(eventId, TENANT, "LOGIN"), "1-1-1-1-1"), channel);
        consumer.onMessage(message("{\"eventId\":null,\"tenantId\":[],\"eventType\":{}}", eventId), channel);

        verify(channel, times(3)).basicReject(TAG, false);
        verify(channel, never()).basicAck(anyLong(), anyBoolean());
    }
}