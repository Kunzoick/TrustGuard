package com.trustguard.infrastructure.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import com.rabbitmq.client.GetResponse;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.OutboxRow;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.Outcome;
import com.trustguard.infrastructure.messaging.OutboxPublisher.Result;
import com.trustguard.shared.enums.EventType;

import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** B-011b AC 5 (Rulings 147, 150, 151): the publisher against a real broker, with the real template. */
class OutboxPublisherIntegrationTest {

    private static final MessagingProperties NAMES = RabbitTestSupport.NAMES;
    private static final String NACK_QUEUE = "trustguard.it.nack";
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final Duration LONG_WAIT = Duration.ofSeconds(10);
    private static final String UNREACHABLE_HOST = "127.0.0.1";
    private static final int UNREACHABLE_PORT = 1;
    private static final int DELIVERY_MODE_PERSISTENT = 2;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static CachingConnectionFactory factory;
    private static RabbitAdmin admin;
    private static RabbitTemplate probe;
    private static OutboxPublisher publisher;

    @BeforeAll
    static void connect() {
        factory = RabbitTestSupport.connectionFactory();
        probe = new RabbitTemplate(factory);
        publisher = new OutboxPublisher(RabbitTopologyConfig.buildOutboxTemplate(factory));
    }

    @AfterAll
    static void disconnect() {
        factory.destroy();
    }

    @BeforeEach
    void declareAndEmpty() {
        admin = RabbitTestSupport.declareTopology(factory);
    }

    @AfterEach
    void removeTheExtraQueue() {
        admin.deleteQueue(NACK_QUEUE);
    }

    private static String payload(String eventType) {
        return "{\"schemaVersion\":1,\"eventType\":\"" + eventType + "\",\"b\":[1,2],\"a\":{\"z\":null}}";
    }

    private static OutboxRow row(String payload) {
        return new OutboxRow(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), payload, 0);
    }

    /** Reads one message straight from the channel, so the properties are the ones the broker stored. */
    private static GetResponse readRaw() {
        return probe.execute(channel -> {
            GetResponse response = null;
            long end = System.nanoTime() + LONG_WAIT.toNanos();
            while (response == null && System.nanoTime() < end) {
                response = channel.basicGet(NAMES.queue(), true);
            }
            return response;
        });
    }

    @Test
    @DisplayName("a publish reaches the bound queue with the exact JSON tree, messageId, persistence and content type")
    void aPublishReachesTheQueue() throws Exception {
        OutboxRow row = row(payload("LOGIN"));

        Result result = publisher.publish(row, WAIT);

        assertThat(result.outcome()).isEqualTo(Outcome.PUBLISHED);
        GetResponse raw = readRaw();
        assertThat(raw).isNotNull();
        assertThat(MAPPER.readTree(new String(raw.getBody(), StandardCharsets.UTF_8)))
                .isEqualTo(MAPPER.readTree(row.payloadJson()));
        assertThat(raw.getProps().getMessageId()).isEqualTo(row.eventId().toString());
        assertThat(raw.getProps().getCorrelationId()).isEqualTo(row.eventId().toString());
        assertThat(raw.getProps().getDeliveryMode()).isEqualTo(DELIVERY_MODE_PERSISTENT);
        assertThat(raw.getProps().getContentType()).isEqualTo("application/json");
        assertThat(raw.getEnvelope().getRoutingKey()).isEqualTo("signals.login");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(EventType.class)
    @DisplayName("every event type is routed as signals.<lower-case type>")
    void everyEventTypeHasItsRoutingKey(EventType type) {
        Result result = publisher.publish(row(payload(type.name())), WAIT);

        assertThat(result.outcome()).isEqualTo(Outcome.PUBLISHED);
        Message message = probe.receive(NAMES.queue(), LONG_WAIT.toMillis());
        assertThat(message).isNotNull();
        assertThat(message.getMessageProperties().getReceivedRoutingKey())
                .isEqualTo("signals." + type.name().toLowerCase(java.util.Locale.ROOT));
    }

    @Test
    @DisplayName("an unroutable message (binding removed) is returned by the broker and is RETRY")
    void anUnroutableMessageIsRetry() {
        RabbitTopologyConfig config = new RabbitTopologyConfig();
        Binding binding = config.signalsBinding(config.signalsQueue(NAMES), config.signalsExchange());
        admin.removeBinding(binding);

        Result result = publisher.publish(row(payload("LOGIN")), WAIT);

        assertThat(result.outcome()).isEqualTo(Outcome.RETRY);
    }

    @Test
    @DisplayName("a nack (a second queue that is full and rejects publishes) is RETRY")
    void aNackIsRetry() throws Exception {
        Queue full = QueueBuilder.durable(NACK_QUEUE).maxLength(1).overflow(QueueBuilder.Overflow.rejectPublish)
                .build();
        admin.declareQueue(full);
        admin.declareBinding(BindingBuilder.bind(full).to(new TopicExchange(RabbitTopologyConfig.SIGNALS_EXCHANGE,
                true, false)).with(RabbitTopologyConfig.ROUTING_KEY_PATTERN));

        Result first = publisher.publish(row(payload("LOGIN")), WAIT);
        assertThat(first.outcome()).as("the first message fits").isEqualTo(Outcome.PUBLISHED);
        assertThat(RabbitTestSupport.waitFor(() -> admin.getQueueInfo(NACK_QUEUE).getMessageCount() == 1,
                LONG_WAIT)).isTrue();

        Result second = publisher.publish(row(payload("LOGIN")), WAIT);

        assertThat(second.outcome()).isEqualTo(Outcome.RETRY);
    }

    @Test
    @DisplayName("an unreachable broker is BROKER_UNAVAILABLE with an exception class name")
    void anUnreachableBrokerIsUnavailable() {
        CachingConnectionFactory down = RabbitTestSupport.connectionFactory(UNREACHABLE_HOST, UNREACHABLE_PORT);
        try {
            OutboxPublisher offline = new OutboxPublisher(RabbitTopologyConfig.buildOutboxTemplate(down));

            Result result = offline.publish(row(payload("LOGIN")), WAIT);

            assertThat(result.outcome()).isEqualTo(Outcome.BROKER_UNAVAILABLE);
            assertThat(result.errorClassName()).isNotEmpty();
        } finally {
            down.destroy();
        }
    }
}