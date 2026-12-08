package com.trustguard.infrastructure.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import com.rabbitmq.client.GetResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B-011b AC 1 and 5 (Rules 2.7, Ruling 146): the topology as declared by the real configuration. */
class RabbitTopologyIntegrationTest {

    private static final MessagingProperties NAMES = RabbitTestSupport.NAMES;
    private static final String EXCHANGE = RabbitTopologyConfig.SIGNALS_EXCHANGE;
    private static final Duration WAIT = Duration.ofSeconds(10);

    private static CachingConnectionFactory factory;
    private static RabbitAdmin admin;
    private static RabbitTemplate template;

    @BeforeAll
    static void connect() {
        factory = RabbitTestSupport.connectionFactory();
        template = new RabbitTemplate(factory);
    }

    @AfterAll
    static void disconnect() {
        factory.destroy();
    }

    @BeforeEach
    void declareAndEmpty() {
        admin = RabbitTestSupport.declareTopology(factory);
    }

    private static Map<String, Object> deadLetterArguments() {
        return Map.<String, Object>of("x-dead-letter-exchange", NAMES.deadLetterExchange());
    }

    private static Message message(String text) {
        return MessageBuilder.withBody(text.getBytes(StandardCharsets.UTF_8)).build();
    }

    private static long count(String queue) {
        return admin.getQueueInfo(queue).getMessageCount();
    }

    @Test
    @DisplayName("the signals exchange is a durable topic exchange: the same declaration is accepted, others refused")
    void theSignalsExchangeIsADurableTopicExchange() {
        template.execute(channel -> channel.exchangeDeclare(EXCHANGE, "topic", true, false, null));

        assertThatThrownBy(() -> template.execute(channel -> channel.exchangeDeclare(EXCHANGE, "direct", true,
                false, null))).isInstanceOf(AmqpException.class);
        assertThatThrownBy(() -> template.execute(channel -> channel.exchangeDeclare(EXCHANGE, "topic", false,
                false, null))).isInstanceOf(AmqpException.class);
    }

    @Test
    @DisplayName("the dead-letter exchange is a durable fanout exchange")
    void theDeadLetterExchangeIsFanout() {
        template.execute(channel -> channel.exchangeDeclare(NAMES.deadLetterExchange(), "fanout", true, false,
                null));

        assertThatThrownBy(() -> template.execute(channel -> channel.exchangeDeclare(NAMES.deadLetterExchange(),
                "topic", true, false, null))).isInstanceOf(AmqpException.class);
    }

    @Test
    @DisplayName("the main queue is durable with only x-dead-letter-exchange; other arguments are refused")
    void theMainQueueHasOnlyTheDeadLetterExchangeArgument() {
        template.execute(channel -> channel.queueDeclare(NAMES.queue(), true, false, false,
                deadLetterArguments()));

        assertThatThrownBy(() -> template.execute(channel -> channel.queueDeclare(NAMES.queue(), true, false,
                false, null))).isInstanceOf(AmqpException.class);
        assertThatThrownBy(() -> template.execute(channel -> channel.queueDeclare(NAMES.queue(), true, false,
                false, Map.<String, Object>of("x-dead-letter-exchange", NAMES.deadLetterExchange(),
                        "x-dead-letter-routing-key", "signals.login")))).isInstanceOf(AmqpException.class);
    }

    @Test
    @DisplayName("the dead-letter queue is durable and has no arguments")
    void theDeadLetterQueueHasNoArguments() {
        template.execute(channel -> channel.queueDeclare(NAMES.deadLetterQueue(), true, false, false, null));

        assertThatThrownBy(() -> template.execute(channel -> channel.queueDeclare(NAMES.deadLetterQueue(), true,
                false, false, deadLetterArguments()))).isInstanceOf(AmqpException.class);
    }

    @Test
    @DisplayName("a signals.login message reaches the main queue and not the dead-letter queue")
    void aSignalMessageIsRouted() throws Exception {
        template.send(EXCHANGE, "signals.login", message("{}"));

        assertThat(RabbitTestSupport.waitFor(() -> count(NAMES.queue()) == 1, WAIT)).isTrue();
        assertThat(count(NAMES.deadLetterQueue())).isZero();
    }

    @Test
    @DisplayName("a message rejected without requeue reaches the dead-letter queue (fanout, no routing key needed)")
    void aRejectedMessageReachesTheDeadLetterQueue() throws Exception {
        template.send(EXCHANGE, "signals.login", message("rejected-body"));
        assertThat(RabbitTestSupport.waitFor(() -> count(NAMES.queue()) == 1, WAIT)).isTrue();

        template.execute(channel -> {
            GetResponse response = channel.basicGet(NAMES.queue(), false);
            channel.basicReject(response.getEnvelope().getDeliveryTag(), false);
            return null;
        });

        assertThat(RabbitTestSupport.waitFor(() -> count(NAMES.deadLetterQueue()) == 1, WAIT)).isTrue();
        Message dead = template.receive(NAMES.deadLetterQueue(), WAIT.toMillis());
        assertThat(dead).isNotNull();
        assertThat(new String(dead.getBody(), StandardCharsets.UTF_8)).isEqualTo("rejected-body");
        assertThat(count(NAMES.queue())).isZero();
    }
}