package com.trustguard.infrastructure.messaging;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;

import com.rabbitmq.client.Channel;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** B-011c AC 3 (Ruling 160): the dead-letter consumer logs ids and the reason, acks, and never logs the payload. */
class DeadLetterConsumerTest {

    private static final long TAG = 9;
    private static final String SECRET = "SECRET-PAYLOAD-TEXT";
    private static final String TENANT = UUID.randomUUID().toString();

    private final Channel channel = mock(Channel.class);
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void captureLogs() {
        logs = RabbitTestSupport.capture(DeadLetterConsumer.class);
    }

    @AfterEach
    void releaseLogs() {
        RabbitTestSupport.release(DeadLetterConsumer.class, logs);
    }

    private static Message dead(String body, Object xDeath) {
        MessageProperties properties = new MessageProperties();
        properties.setDeliveryTag(TAG);
        if (xDeath != null) {
            properties.setHeader("x-death", xDeath);
        }
        return new Message(body.getBytes(StandardCharsets.UTF_8), properties);
    }

    private static String body(String eventId) {
        return "{\"eventId\":\"" + eventId + "\",\"tenantId\":\"" + TENANT + "\",\"eventType\":\"LOGIN\","
                + "\"note\":\"" + SECRET + "\"}";
    }

    private List<String> errors() {
        return RabbitTestSupport.messages(logs, Level.ERROR);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"rejected", "expired", "maxlen", "delivery_limit"})
    @DisplayName("a known x-death reason and the readable ids are logged once, the payload never, then ack")
    void aKnownReasonIsLogged(String reason) throws Exception {
        String eventId = UUID.randomUUID().toString();

        new DeadLetterConsumer().onMessage(dead(body(eventId), List.of(Map.of("reason", reason, "count", 1L))),
                channel);

        assertThat(errors()).hasSize(1);
        assertThat(errors().get(0)).contains("reason=" + reason).contains(eventId).contains(TENANT)
                .doesNotContain(SECRET);
        verify(channel).basicAck(TAG, false);
        verify(channel, never()).basicReject(anyLong(), anyBoolean());
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
    }

    @Test
    @DisplayName("a missing, odd or unknown x-death reason is logged as unknown, and the message is still acked")
    void anOddReasonIsUnknown() throws Exception {
        String eventId = UUID.randomUUID().toString();
        DeadLetterConsumer consumer = new DeadLetterConsumer();

        consumer.onMessage(dead(body(eventId), null), channel);
        consumer.onMessage(dead(body(eventId), "a string"), channel);
        consumer.onMessage(dead(body(eventId), List.of()), channel);
        consumer.onMessage(dead(body(eventId), List.of(Map.of("reason", "evil\nforged line"))), channel);

        assertThat(errors()).hasSize(4).allSatisfy(line -> assertThat(line).contains("reason=unknown")
                .doesNotContain("forged"));
        verify(channel, org.mockito.Mockito.times(4)).basicAck(TAG, false);
    }

    @Test
    @DisplayName("an unreadable body logs unreadable ids and still acks, so the queue empties")
    void anUnreadableBodyIsAcked() throws Exception {
        new DeadLetterConsumer().onMessage(dead("not json " + SECRET, List.of(Map.of("reason", "rejected"))), channel);

        assertThat(errors()).hasSize(1);
        assertThat(errors().get(0)).contains("tenantId=unreadable").contains("eventId=unreadable")
                .doesNotContain(SECRET);
        verify(channel).basicAck(TAG, false);
    }
}