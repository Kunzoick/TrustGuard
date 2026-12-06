package com.trustguard.api.ingestion;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;

import com.trustguard.infrastructure.messaging.RabbitTestSupport;
import com.trustguard.signals.SignalsRedisIntegrationTestBase;

import tools.jackson.databind.json.JsonMapper;

import static com.trustguard.api.ingestion.IngestionTestSupport.parse;
import static com.trustguard.api.ingestion.IngestionTestSupport.postJson;
import static com.trustguard.api.ingestion.IngestionTestSupport.validBody;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-011b AC 5: a login POST with real PostgreSQL and a real RabbitMQ gives 202 and the message on the queue with
 * the same event id, published by the scheduled poller. The context is dirtied afterwards so no poller keeps
 * running over the shared database in later test classes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "trustguard.outbox.poller.enabled=true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OutboxPipelineEndToEndTest extends SignalsRedisIntegrationTestBase {

    private static final int HTTP_ACCEPTED = 202;
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final long RECEIVE_MILLIS = 1000;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final List<String> ALLOWED_TEMPLATE_USERS = List.of("outboxPublisher", "rabbitMessagingTemplate");

    private static CachingConnectionFactory probeFactory;
    private static RabbitTemplate probe;

    /** The real broker replaces Boot's connection factory, so no property ordering is involved. */
    @TestConfiguration(proxyBeanMethods = false)
    static class BrokerConfig {
        @Bean
        ConnectionFactory connectionFactory() {
            return RabbitTestSupport.connectionFactory();
        }
    }

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private ConfigurableListableBeanFactory beanFactory;

    @BeforeAll
    static void connectProbe() {
        probeFactory = RabbitTestSupport.connectionFactory();
        probe = new RabbitTemplate(probeFactory);
    }

    @AfterAll
    static void closeProbe() {
        probeFactory.destroy();
    }

    @BeforeEach
    void emptyTheOutboxAndTheQueues() {
        SUPERUSER.update("DELETE FROM outbox_events");
        RabbitTestSupport.declareTopology(probeFactory);
    }

    private Message receiveFor(String eventId) throws Exception {
        long end = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < end) {
            Message message = probe.receive(RabbitTestSupport.NAMES.queue(), RECEIVE_MILLIS);
            if (message != null && eventId.equalsIgnoreCase(message.getMessageProperties().getMessageId())) {
                return message;
            }
        }
        return null;
    }

    @Test
    @DisplayName("a login is 202, and the poller puts a message with the same event id on the queue")
    @SuppressWarnings("unchecked")
    void aLoginReachesTheQueue() throws Exception {
        Seeded seeded = seed();
        String authorization = IngestionTestSupport.authorization(SUPERUSER, seeded.tenantId(),
                seeded.projectId(), "TRACK");

        HttpResponse<String> response = postJson(port, validBody(), authorization);

        assertThat(response.statusCode()).isEqualTo(HTTP_ACCEPTED);
        String eventId = (String) parse(response).get("eventId");
        Message message = receiveFor(eventId);
        assertThat(message).as("a message for event " + eventId + " arrived").isNotNull();
        Map<String, Object> body = (Map<String, Object>) MAPPER.readValue(
                new String(message.getBody(), StandardCharsets.UTF_8), Object.class);
        assertThat((String) body.get("eventId")).isEqualToIgnoringCase(eventId);
        assertThat(body.get("eventType")).isEqualTo("LOGIN");
        assertThat(message.getMessageProperties().getReceivedRoutingKey()).isEqualTo("signals.login");
        assertThat(RabbitTestSupport.waitFor(() -> "PUBLISHED".equals(SUPERUSER.queryForObject(
                        "SELECT status FROM outbox_events WHERE event_id = ?::uuid", String.class, eventId)),
                Duration.ofSeconds(10))).isTrue();
    }

    @Test
    @DisplayName("only OutboxPublisher (and Boot's own messaging template) depends on the outbox template")
    void onlyThePublisherDependsOnTheOutboxTemplate() {
        String[] dependents = beanFactory.getDependentBeans("outboxRabbitTemplate");

        assertThat(dependents).as("dependents: " + Arrays.toString(dependents)).contains("outboxPublisher");
        assertThat(Arrays.asList(dependents)).isSubsetOf(ALLOWED_TEMPLATE_USERS);
    }
}