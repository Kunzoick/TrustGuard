package com.trustguard.infrastructure.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.trustguard.shared.messaging.SignalHandler;
import com.trustguard.shared.messaging.SignalMessage;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;

/** B-011d AC 5 (Rulings 167, 168b): the handler and store cardinality, and a restart that must not attach. */
class ConsumerWiringTest {

    private static final MessagingProperties NAMES = RabbitTestSupport.NAMES;
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final String TENANT = UUID.randomUUID().toString();

    /** A store that lives in memory. */
    private static final class MemoryStore implements ProcessedEventStore {
        private final Set<String> done = ConcurrentHashMap.newKeySet();

        @Override
        public boolean isProcessed(SignalMessage message) {
            return done.contains(message.eventId().value());
        }

        @Override
        public void markProcessed(SignalMessage message) {
            done.add(message.eventId().value());
        }
    }

    private static CachingConnectionFactory probeFactory;
    private static RabbitTemplate probe;
    private static RabbitAdmin admin;

    @BeforeAll
    static void connect() {
        probeFactory = RabbitTestSupport.connectionFactory();
        probe = new RabbitTemplate(probeFactory);
    }

    @AfterAll
    static void disconnect() {
        probeFactory.destroy();
    }

    @BeforeEach
    void declareAndEmpty() {
        admin = RabbitTestSupport.declareTopology(probeFactory);
    }

    /** With more than one handler the first one is primary, so the store-present path is covered as well. */
    private static AnnotationConfigApplicationContext context(int handlers, int stores, List<String> seen) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean("connectionFactory", CachingConnectionFactory.class,
                () -> RabbitTestSupport.connectionFactory());
        for (int i = 0; i < handlers; i++) {
            SignalHandler handler = m -> seen.add(m.eventId().value());
            boolean primary = i == 0 && handlers > 1;
            context.registerBean("handler" + i, SignalHandler.class, () -> handler,
                    definition -> definition.setPrimary(primary));
        }
        for (int i = 0; i < stores; i++) {
            ProcessedEventStore store = new MemoryStore();
            context.registerBean("store" + i, ProcessedEventStore.class, () -> store);
        }
        context.register(RabbitTopologyConfig.class, ConsumerConfig.class);
        return context;
    }

    private static void publish(String id) {
        probe.send(RabbitTopologyConfig.SIGNALS_EXCHANGE, "signals.login", MessageBuilder.withBody(
                ("{\"eventId\":\"" + id + "\",\"tenantId\":\"" + TENANT + "\",\"eventType\":\"LOGIN\"}")
                        .getBytes(StandardCharsets.UTF_8)).setMessageId(id).build());
    }

    private static long count() {
        return admin.getQueueInfo(NAMES.queue()).getMessageCount();
    }

    private static long consumers() {
        return admin.getQueueInfo(NAMES.queue()).getConsumerCount();
    }

    private static long occurrences(List<String> seen, String id) {
        return seen.stream().filter(id::equals).count();
    }

    @Test
    @DisplayName("one store and one handler: the consumer starts and a duplicate is skipped")
    void aStoreAndOneHandlerSkipADuplicate() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        AnnotationConfigApplicationContext context = context(1, 1, seen);
        try {
            context.refresh();
            String id = UUID.randomUUID().toString();
            String sentinel = UUID.randomUUID().toString();

            publish(id);
            publish(id);
            publish(sentinel);

            assertThat(RabbitTestSupport.waitFor(() -> seen.contains(sentinel), WAIT)).isTrue();
            assertThat(occurrences(seen, id)).isEqualTo(1);
        } finally {
            context.close();
        }
    }

    @Test
    @DisplayName("one handler and no store: one fixed WARN, and a duplicate is handled twice")
    void noStoreGivesAWarnAndNoDedupe() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        ListAppender<ILoggingEvent> logs = RabbitTestSupport.capture(ConsumerConfig.class);
        AnnotationConfigApplicationContext context = context(1, 0, seen);
        try {
            context.refresh();
            String id = UUID.randomUUID().toString();

            publish(id);
            publish(id);

            assertThat(RabbitTestSupport.waitFor(() -> occurrences(seen, id) == 2, WAIT)).isTrue();
            List<String> warnings = RabbitTestSupport.messages(logs, Level.WARN);
            assertThat(warnings).hasSize(1);
            assertThat(warnings.get(0)).contains("duplicates may be handled twice");
        } finally {
            context.close();
            RabbitTestSupport.release(ConsumerConfig.class, logs);
        }
    }

    @Test
    @DisplayName("two stores are not exactly one: one fixed WARN, the raw handler runs, a duplicate is handled twice")
    void twoStoresMeanNoDedupe() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        ListAppender<ILoggingEvent> logs = RabbitTestSupport.capture(ConsumerConfig.class);
        AnnotationConfigApplicationContext context = context(1, 2, seen);
        try {
            context.refresh();
            String id = UUID.randomUUID().toString();

            publish(id);
            publish(id);

            assertThat(RabbitTestSupport.waitFor(() -> occurrences(seen, id) == 2, WAIT)).isTrue();
            List<String> warnings = RabbitTestSupport.messages(logs, Level.WARN);
            assertThat(warnings).hasSize(1);
            assertThat(warnings.get(0)).contains("duplicates may be handled twice");
        } finally {
            context.close();
            RabbitTestSupport.release(ConsumerConfig.class, logs);
        }
    }

    @Test
    @DisplayName("two handlers (the first primary) and a store stay inert: no consumer, the queue keeps its message")
    void twoHandlersStayInert() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        AnnotationConfigApplicationContext context = context(2, 1, seen);
        try {
            context.refresh();

            publish(UUID.randomUUID().toString());

            assertThat(RabbitTestSupport.waitFor(() -> count() == 1, WAIT)).isTrue();
            Thread.sleep(1500);
            assertThat(consumers()).isZero();
            assertThat(seen).isEmpty();
        } finally {
            context.close();
        }
    }

    @Test
    @DisplayName("zero handlers: stop then start the context does not attach a consumer; the queue keeps its message")
    void aRestartWithZeroHandlersDoesNotAttach() throws Exception {
        assertRestartStaysInert(0);
    }

    @Test
    @DisplayName("two handlers (one primary): stop then start the context does not attach a consumer")
    void aRestartWithTwoHandlersDoesNotAttach() throws Exception {
        assertRestartStaysInert(2);
    }

    private void assertRestartStaysInert(int handlers) throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        AnnotationConfigApplicationContext context = context(handlers, 1, seen);
        try {
            context.refresh();
            publish(UUID.randomUUID().toString());
            assertThat(RabbitTestSupport.waitFor(() -> count() == 1, WAIT)).isTrue();

            context.stop();
            context.start();

            Thread.sleep(2500);
            assertThat(consumers()).as("no consumer on the signals queue after the restart").isZero();
            assertThat(count()).isEqualTo(1);
            assertThat(seen).isEmpty();
            assertThat(admin.getQueueInfo(NAMES.deadLetterQueue()).getMessageCount()).isZero();
        } finally {
            context.close();
        }
    }
}