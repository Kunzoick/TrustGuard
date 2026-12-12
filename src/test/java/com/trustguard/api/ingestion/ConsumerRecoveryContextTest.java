package com.trustguard.api.ingestion;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;

import com.trustguard.infrastructure.messaging.MessagingProperties;
import com.trustguard.infrastructure.messaging.RabbitTestSupport;
import com.trustguard.shared.messaging.SignalHandler;
import com.trustguard.shared.messaging.SignalMessage;
import com.trustguard.signals.SignalsRedisIntegrationTestBase;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-011c AC 4 (Rule 2.8, Rulings 157 and 161): the application starts with the broker unreachable and both
 * consumers enabled; when the broker comes back the consumers attach by themselves and handle a message.
 */
@SpringBootTest(properties = "trustguard.messaging.consumer.enabled=true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ConsumerRecoveryContextTest extends SignalsRedisIntegrationTestBase {

    private static final MessagingProperties NAMES = RabbitTestSupport.NAMES;
    private static final Duration WAIT = Duration.ofSeconds(60);

    /** Collects the ids of the handled messages. */
    static class RecordingHandler implements SignalHandler {
        private final List<String> ids = new CopyOnWriteArrayList<>();

        @Override
        public void handle(SignalMessage message) {
            ids.add(message.eventId().value());
        }

        List<String> ids() {
            return List.copyOf(ids);
        }
    }

    /** The application's factory starts on a closed port; the handler is the one SignalHandler bean. */
    @TestConfiguration(proxyBeanMethods = false)
    static class BrokerDownConfig {
        @Bean
        CachingConnectionFactory connectionFactory() {
            return RabbitTestSupport.connectionFactory("127.0.0.1", 1);
        }

        @Bean
        RecordingHandler recordingHandler() {
            return new RecordingHandler();
        }
    }

    @Autowired
    private CachingConnectionFactory appFactory;

    @Autowired
    private RecordingHandler handler;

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
        probeAdmin.deleteExchange("trustguard.signals");
        probeAdmin.deleteExchange(NAMES.deadLetterExchange());
    }

    private static boolean hasOneConsumer(String queue) {
        try {
            QueueInformation info = probeAdmin.getQueueInfo(queue);
            return info != null && info.getConsumerCount() == 1;
        } catch (AmqpException ex) {
            return false;
        }
    }

    @Test
    @DisplayName("the context starts with the broker down; when it is back both consumers attach and a message "
            + "is handled and acked")
    void theConsumersAttachWhenTheBrokerComesBack() throws Exception {
        appFactory.setHost(RabbitTestSupport.broker().getHost());
        appFactory.setPort(RabbitTestSupport.broker().getAmqpPort());
        appFactory.resetConnection();

        assertThat(RabbitTestSupport.waitFor(() -> hasOneConsumer(NAMES.queue()), WAIT))
                .as("the signal consumer attached").isTrue();
        assertThat(RabbitTestSupport.waitFor(() -> hasOneConsumer(NAMES.deadLetterQueue()), WAIT))
                .as("the dead-letter consumer attached").isTrue();
        String id = UUID.randomUUID().toString();
        Message message = MessageBuilder.withBody(("{\"eventId\":\"" + id + "\",\"tenantId\":\""
                        + UUID.randomUUID() + "\",\"eventType\":\"LOGIN\"}").getBytes(StandardCharsets.UTF_8))
                .setMessageId(id).build();

        probe.send("trustguard.signals", "signals.login", message);

        assertThat(RabbitTestSupport.waitFor(() -> handler.ids().contains(id), WAIT)).isTrue();
        assertThat(RabbitTestSupport.waitFor(() -> probeAdmin.getQueueInfo(NAMES.queue()).getMessageCount() == 0,
                WAIT)).isTrue();
    }
}