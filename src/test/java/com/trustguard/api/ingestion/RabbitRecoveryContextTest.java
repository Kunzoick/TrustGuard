package com.trustguard.api.ingestion;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;

import com.rabbitmq.client.GetResponse;
import com.trustguard.infrastructure.messaging.MessagingProperties;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.Outcome;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.OutboxRow;
import com.trustguard.infrastructure.messaging.OutboxPublisher;
import com.trustguard.infrastructure.messaging.RabbitTestSupport;
import com.trustguard.signals.SignalsRedisIntegrationTestBase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B-011b R2 (Rule 2.8, Ruling 146): the application starts with the broker unreachable, and when the broker comes
 * back the application's own RabbitAdmin declares the whole topology. The test itself declares nothing: it only
 * deletes, checks passively and publishes through the application's publisher bean.
 */
@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RabbitRecoveryContextTest extends SignalsRedisIntegrationTestBase {

    private static final MessagingProperties NAMES = RabbitTestSupport.NAMES;
    private static final String SIGNALS_EXCHANGE = "trustguard.signals";
    private static final String UNREACHABLE_HOST = "127.0.0.1";
    private static final int UNREACHABLE_PORT = 1;
    private static final Duration WAIT = Duration.ofSeconds(10);

    /** The application's connection factory starts on a closed port, so no declaration can happen at startup. */
    @TestConfiguration(proxyBeanMethods = false)
    static class BrokerDownConfig {
        @Bean
        CachingConnectionFactory connectionFactory() {
            return RabbitTestSupport.connectionFactory(UNREACHABLE_HOST, UNREACHABLE_PORT);
        }
    }

    @Autowired
    private CachingConnectionFactory appFactory;

    @Autowired
    private OutboxPublisher publisher;

    private static CachingConnectionFactory probeFactory;
    private static RabbitAdmin probeAdmin;
    private static RabbitTemplate probe;

    @BeforeAll
    static void connectProbe() {
        probeFactory = RabbitTestSupport.connectionFactory();
        probeAdmin = new RabbitAdmin(probeFactory);
        probe = new RabbitTemplate(probeFactory);
    }

    @AfterAll
    static void closeProbe() {
        probeFactory.destroy();
    }

    @BeforeEach
    void wipeTheTopology() {
        probeAdmin.deleteQueue(NAMES.queue());
        probeAdmin.deleteQueue(NAMES.deadLetterQueue());
        probeAdmin.deleteExchange(SIGNALS_EXCHANGE);
        probeAdmin.deleteExchange(NAMES.deadLetterExchange());
    }

    private static boolean queueExists(String name) {
        try {
            return probe.execute(channel -> {
                channel.queueDeclarePassive(name);
                return true;
            });
        } catch (AmqpException ex) {
            return false;
        }
    }

    private static boolean exchangeExists(String name) {
        try {
            return probe.execute(channel -> {
                channel.exchangeDeclarePassive(name);
                return true;
            });
        } catch (AmqpException ex) {
            return false;
        }
    }

    private static long count(String queue) {
        return probeAdmin.getQueueInfo(queue).getMessageCount();
    }

    private static OutboxRow row() {
        String eventId = UUID.randomUUID().toString();
        return new OutboxRow(UUID.randomUUID(), UUID.randomUUID(), UUID.fromString(eventId),
                "{\"schemaVersion\":1,\"eventId\":\"" + eventId + "\",\"eventType\":\"LOGIN\"}", 0);
    }

    @Test
    @DisplayName("the context starts with the broker down; when it is back the application declares the topology "
            + "itself, and the publisher bean reaches the queue")
    void theApplicationDeclaresItsTopologyWhenTheBrokerComesBack() throws Exception {
        assertThat(exchangeExists(SIGNALS_EXCHANGE)).as("signals exchange before").isFalse();
        assertThat(exchangeExists(NAMES.deadLetterExchange())).as("dead-letter exchange before").isFalse();
        assertThat(queueExists(NAMES.queue())).as("main queue before").isFalse();
        assertThat(queueExists(NAMES.deadLetterQueue())).as("dead-letter queue before").isFalse();

        appFactory.setHost(RabbitTestSupport.broker().getHost());
        appFactory.setPort(RabbitTestSupport.broker().getAmqpPort());
        appFactory.resetConnection();
        appFactory.createConnection().close();

        assertThat(exchangeExists(SIGNALS_EXCHANGE)).as("signals exchange after").isTrue();
        assertThat(exchangeExists(NAMES.deadLetterExchange())).as("dead-letter exchange after").isTrue();
        assertThat(queueExists(NAMES.queue())).as("main queue after").isTrue();
        assertThat(queueExists(NAMES.deadLetterQueue())).as("dead-letter queue after").isTrue();
        probe.execute(channel -> channel.queueDeclare(NAMES.queue(), true, false, false,
                Map.<String, Object>of("x-dead-letter-exchange", NAMES.deadLetterExchange())));
        assertThatThrownBy(() -> probe.execute(channel -> channel.queueDeclare(NAMES.queue(), true, false, false,
                null))).as("the main queue carries the dead-letter argument").isInstanceOf(AmqpException.class);

        OutboxRow first = row();
        assertThat(publisher.publish(first, WAIT).outcome()).isEqualTo(Outcome.PUBLISHED);
        Message arrived = probe.receive(NAMES.queue(), WAIT.toMillis());
        assertThat(arrived).as("the published message reached the queue, so the binding exists").isNotNull();
        assertThat(arrived.getMessageProperties().getMessageId()).isEqualTo(first.eventId().toString());
        assertThat(new String(arrived.getBody(), StandardCharsets.UTF_8)).isEqualTo(first.payloadJson());

        assertThat(publisher.publish(row(), WAIT).outcome()).isEqualTo(Outcome.PUBLISHED);
        assertThat(RabbitTestSupport.waitFor(() -> count(NAMES.queue()) == 1, WAIT)).isTrue();
        probe.execute(channel -> {
            GetResponse response = channel.basicGet(NAMES.queue(), false);
            channel.basicReject(response.getEnvelope().getDeliveryTag(), false);
            return null;
        });
        assertThat(RabbitTestSupport.waitFor(() -> count(NAMES.deadLetterQueue()) == 1, WAIT))
                .as("a rejected message reaches the dead-letter queue, so its binding exists").isTrue();
    }
}