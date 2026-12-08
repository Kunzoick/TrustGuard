package com.trustguard.api.ingestion;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.annotation.DirtiesContext;

import com.trustguard.infrastructure.messaging.OutboxPoller;
import com.trustguard.infrastructure.messaging.OutboxPublisher;
import com.trustguard.infrastructure.messaging.RabbitTestSupport;
import com.trustguard.signals.SignalsRedisIntegrationTestBase;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import tools.jackson.databind.json.JsonMapper;

import static com.trustguard.api.ingestion.IngestionTestSupport.parse;
import static com.trustguard.api.ingestion.IngestionTestSupport.postJson;
import static com.trustguard.api.ingestion.IngestionTestSupport.validBody;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-011b AC 4 and 5, R3 (Rules 2.8 and 3.3): with RabbitMQ unreachable and the poller running, a login is still 202
 * and its outbox row stays PENDING with retry_count 0 and no next_attempt_at. When the broker becomes reachable
 * the poller publishes the row and the message arrives with the same event id. The logs of the poller and the
 * publisher never contain payload text or a credential (Rule 14.7).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"trustguard.outbox.poller.enabled=true", "trustguard.outbox.poller.max-poll-backoff=2s"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OutboxPipelineBrokerDownTest extends SignalsRedisIntegrationTestBase {

    private static final int HTTP_ACCEPTED = 202;
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final long RECEIVE_MILLIS = 1000;
    private static final String UNREACHABLE_HOST = "127.0.0.1";
    private static final int UNREACHABLE_PORT = 1;
    // The payload of the event and the credentials of RabbitTestSupport: none may appear in a log line.
    private static final String[] FORBIDDEN_IN_LOGS = {"user-42", "203.0.113.7", "trustguard-test-only",
            "trustguard_test"};
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** The application's connection factory starts on a closed port; the test moves it to the broker later. */
    @TestConfiguration(proxyBeanMethods = false)
    static class BrokerDownConfig {
        @Bean
        CachingConnectionFactory connectionFactory() {
            return RabbitTestSupport.connectionFactory(UNREACHABLE_HOST, UNREACHABLE_PORT);
        }
    }

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private CachingConnectionFactory appFactory;

    private static CachingConnectionFactory probeFactory;
    private static RabbitTemplate probe;

    private ListAppender<ILoggingEvent> pollerLogs;
    private ListAppender<ILoggingEvent> publisherLogs;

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
    void captureAndEmpty() {
        pollerLogs = RabbitTestSupport.capture(OutboxPoller.class);
        publisherLogs = RabbitTestSupport.capture(OutboxPublisher.class);
        SUPERUSER.update("DELETE FROM outbox_events");
        RabbitTestSupport.declareTopology(probeFactory);
    }

    @AfterEach
    void release() {
        RabbitTestSupport.release(OutboxPoller.class, pollerLogs);
        RabbitTestSupport.release(OutboxPublisher.class, publisherLogs);
    }

    private static String allText(ListAppender<ILoggingEvent> appender) {
        StringBuilder text = new StringBuilder();
        for (ILoggingEvent event : new ArrayList<>(appender.list)) {
            text.append(event.getFormattedMessage()).append('\n');
            if (event.getThrowableProxy() != null) {
                text.append(event.getThrowableProxy().getMessage()).append('\n');
            }
        }
        return text.toString();
    }

    private static String statusOf(String eventId) {
        return SUPERUSER.queryForObject("SELECT status FROM outbox_events WHERE event_id = ?::uuid",
                String.class, eventId);
    }

    private Message receiveFor(String eventId) {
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
    @DisplayName("202 while the broker is down, the row waits untouched, and it is published once the broker is back")
    @SuppressWarnings("unchecked")
    void aLoginSurvivesAnOutageAndIsPublishedAfterwards() throws Exception {
        Seeded seeded = seed();
        String authorization = IngestionTestSupport.authorization(SUPERUSER, seeded.tenantId(),
                seeded.projectId(), "TRACK");

        HttpResponse<String> response = postJson(port, validBody(), authorization);

        assertThat(response.statusCode()).isEqualTo(HTTP_ACCEPTED);
        String eventId = (String) parse(response).get("eventId");
        assertThat(RabbitTestSupport.waitFor(() -> !RabbitTestSupport.messages(pollerLogs, Level.WARN).isEmpty(),
                WAIT)).as("the poller ran and found the broker unavailable").isTrue();
        assertThat(statusOf(eventId)).isEqualTo("PENDING");
        assertThat(SUPERUSER.queryForObject("SELECT retry_count FROM outbox_events WHERE event_id = ?::uuid",
                Integer.class, eventId)).isZero();
        assertThat(SUPERUSER.queryForObject("SELECT next_attempt_at IS NULL FROM outbox_events "
                + "WHERE event_id = ?::uuid", Boolean.class, eventId)).isTrue();

        appFactory.setHost(RabbitTestSupport.broker().getHost());
        appFactory.setPort(RabbitTestSupport.broker().getAmqpPort());
        appFactory.resetConnection();

        assertThat(RabbitTestSupport.waitFor(() -> "PUBLISHED".equals(statusOf(eventId)), WAIT))
                .as("the row is PUBLISHED after the broker is reachable").isTrue();
        Message message = receiveFor(eventId);
        assertThat(message).as("a message for event " + eventId + " arrived").isNotNull();
        Map<String, Object> body = (Map<String, Object>) MAPPER.readValue(
                new String(message.getBody(), StandardCharsets.UTF_8), Object.class);
        assertThat((String) body.get("eventId")).isEqualToIgnoringCase(eventId);
        assertThat(SUPERUSER.queryForObject("SELECT retry_count FROM outbox_events WHERE event_id = ?::uuid",
                Integer.class, eventId)).isZero();

        String text = allText(pollerLogs) + allText(publisherLogs);
        for (String forbidden : FORBIDDEN_IN_LOGS) {
            assertThat(text).as("log text must not contain " + forbidden.length() + " characters of secret")
                    .doesNotContain(forbidden);
        }
    }
}