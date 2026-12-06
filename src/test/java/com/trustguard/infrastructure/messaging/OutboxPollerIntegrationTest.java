package com.trustguard.infrastructure.messaging;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import com.trustguard.infrastructure.messaging.RabbitTestSupport.MutableClock;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-011b AC 5 (Rulings 135, 147, 148): the real repository, publisher and poller on real PostgreSQL and RabbitMQ.
 * The poller is built by hand, so no Spring context and no scheduling thread is involved.
 */
class OutboxPollerIntegrationTest {

    private static final String SUPERUSER = "trustguard";
    private static final String TEST_PASSWORD = "test-only-not-for-production";
    private static final String APP_PASSWORD = "trustguard_app_dev";
    private static final String NACK_QUEUE = "trustguard.it.poller.nack";
    private static final String UNREACHABLE_HOST = "127.0.0.1";
    private static final int UNREACHABLE_PORT = 1;
    private static final int ROWS = 3;
    private static final int MAX_CYCLES = 12;
    private static final long CYCLE_PAUSE_MILLIS = 60;
    private static final Duration WAIT = Duration.ofSeconds(15);

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("trustguard_outbox_pipeline").withUsername(SUPERUSER).withPassword(SUPERUSER);
    private static final JdbcTemplate ADMIN;
    private static final DriverManagerDataSource PLATFORM_SOURCE;

    static {
        POSTGRES.start();
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .placeholders(Map.of("trustguardAppPassword", APP_PASSWORD,
                        "trustguardAuthResolverPassword", TEST_PASSWORD,
                        "trustguardPlatformPassword", TEST_PASSWORD))
                .load().migrate();
        ADMIN = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()));
        PLATFORM_SOURCE = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "trustguard_platform", TEST_PASSWORD);
    }

    private UUID tenantId;

    @BeforeEach
    void emptyTheOutboxAndSeedATenant() {
        ADMIN.update("DELETE FROM outbox_events");
        tenantId = UUID.randomUUID();
        ADMIN.update("INSERT INTO tenants (id, name, category) VALUES (?, ?, 'GENERAL')", tenantId,
                "tenant-" + tenantId);
    }

    private UUID seedRow() {
        UUID eventId = UUID.randomUUID();
        String payload = "{\"schemaVersion\":1,\"eventId\":\"" + eventId + "\",\"tenantId\":\"" + tenantId
                + "\",\"eventType\":\"LOGIN\",\"actorId\":\"user-42\"}";
        ADMIN.update("INSERT INTO outbox_events (tenant_id, event_id, event_received_at, payload) "
                + "VALUES (?, ?, now(), CAST(? AS jsonb))", tenantId, eventId, payload);
        return eventId;
    }

    private String status(UUID eventId) {
        return ADMIN.queryForObject("SELECT status FROM outbox_events WHERE event_id = ?", String.class, eventId);
    }

    private int retryCount(UUID eventId) {
        return ADMIN.queryForObject("SELECT retry_count FROM outbox_events WHERE event_id = ?", Integer.class,
                eventId);
    }

    private OutboxPoller pollerOn(CachingConnectionFactory factory, Clock clock) {
        OutboxPollerRepository repository = new OutboxPollerRepository(PLATFORM_SOURCE,
                new OutboxProperties(5, Duration.ofMillis(1), 20));
        OutboxPublisher publisher = new OutboxPublisher(RabbitTopologyConfig.buildOutboxTemplate(factory));
        return new OutboxPoller(repository, publisher, new OutboxPollerProperties(Duration.ofSeconds(1),
                Duration.ofSeconds(5), Duration.ofSeconds(20), Duration.ofSeconds(30)), clock);
    }

    @Test
    @DisplayName("with the broker unreachable the rows stay PENDING with no retry count; when it is back they drain")
    void rowsWaitForTheBrokerAndThenDrain() throws Exception {
        CachingConnectionFactory probeFactory = RabbitTestSupport.connectionFactory();
        CachingConnectionFactory publishFactory = RabbitTestSupport.connectionFactory(UNREACHABLE_HOST,
                UNREACHABLE_PORT);
        try {
            RabbitAdmin admin = RabbitTestSupport.declareTopology(probeFactory);
            MutableClock clock = new MutableClock(Instant.now());
            OutboxPoller poller = pollerOn(publishFactory, clock);
            List<UUID> events = List.of(seedRow(), seedRow(), seedRow());

            poller.poll();

            for (UUID event : events) {
                assertThat(status(event)).isEqualTo("PENDING");
                assertThat(retryCount(event)).isZero();
                assertThat(ADMIN.queryForObject("SELECT next_attempt_at IS NULL FROM outbox_events "
                        + "WHERE event_id = ?", Boolean.class, event)).isTrue();
            }

            publishFactory.setHost(RabbitTestSupport.broker().getHost());
            publishFactory.setPort(RabbitTestSupport.broker().getAmqpPort());
            publishFactory.resetConnection();
            clock.advance(Duration.ofSeconds(5));
            poller.poll();

            for (UUID event : events) {
                assertThat(status(event)).isEqualTo("PUBLISHED");
            }
            assertThat(RabbitTestSupport.waitFor(() -> admin.getQueueInfo(
                    RabbitTestSupport.NAMES.queue()).getMessageCount() == ROWS, WAIT)).isTrue();
        } finally {
            publishFactory.destroy();
            probeFactory.destroy();
        }
    }

    @Test
    @DisplayName("five nacks end as FAILED with one ERROR line that carries the ids and the code only")
    void fiveNacksEndAsFailed() throws Exception {
        CachingConnectionFactory factory = RabbitTestSupport.connectionFactory();
        ListAppender<ILoggingEvent> logs = RabbitTestSupport.capture(OutboxPoller.class);
        RabbitAdmin admin = RabbitTestSupport.declareTopology(factory);
        try {
            Queue full = QueueBuilder.durable(NACK_QUEUE).maxLength(1)
                    .overflow(QueueBuilder.Overflow.rejectPublish).build();
            admin.declareQueue(full);
            admin.declareBinding(BindingBuilder.bind(full).to(new TopicExchange(
                            RabbitTopologyConfig.SIGNALS_EXCHANGE, true, false))
                    .with(RabbitTopologyConfig.ROUTING_KEY_PATTERN));
            Message filler = MessageBuilder.withBody("filler".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                    .build();
            new RabbitTemplate(factory).send(RabbitTopologyConfig.SIGNALS_EXCHANGE, "signals.login", filler);
            assertThat(RabbitTestSupport.waitFor(() -> admin.getQueueInfo(NACK_QUEUE).getMessageCount() == 1,
                    WAIT)).isTrue();
            OutboxPoller poller = pollerOn(factory, Clock.systemUTC());
            UUID event = seedRow();

            for (int cycle = 0; cycle < MAX_CYCLES && !"FAILED".equals(status(event)); cycle++) {
                poller.poll();
                Thread.sleep(CYCLE_PAUSE_MILLIS);
            }

            assertThat(status(event)).isEqualTo("FAILED");
            assertThat(retryCount(event)).isEqualTo(5);
            List<String> errors = RabbitTestSupport.messages(logs, Level.ERROR);
            assertThat(errors).hasSize(1);
            assertThat(errors.get(0)).contains("OUTBOX_PUBLISH_FAILED").contains(event.toString())
                    .contains(tenantId.toString()).doesNotContain("LOGIN").doesNotContain("user-42");
        } finally {
            admin.deleteQueue(NACK_QUEUE);
            RabbitTestSupport.release(OutboxPoller.class, logs);
            factory.destroy();
        }
    }
}