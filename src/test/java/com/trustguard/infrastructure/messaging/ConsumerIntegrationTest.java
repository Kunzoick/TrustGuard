package com.trustguard.infrastructure.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.trustguard.shared.error.SignalHandlingException;
import com.trustguard.shared.messaging.SignalHandler;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;

/** B-011c AC 2 and 3 (Rulings 157, 158, 160, 161, 165): the two consumers against a real broker. */
class ConsumerIntegrationTest {

    private static final MessagingProperties NAMES = RabbitTestSupport.NAMES;
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final Duration FIRST_DELIVERY_WAIT = Duration.ofSeconds(30);
    private static final Duration REDELIVERY_WAIT = Duration.ofSeconds(90);
    private static final String TENANT = UUID.randomUUID().toString();
    private static final String SECRET = "SECRET-PAYLOAD-TEXT";

    private static CachingConnectionFactory consumerFactory;
    private static CachingConnectionFactory probeFactory;
    private static RabbitTemplate probe;
    private static RabbitAdmin admin;

    private final List<SimpleMessageListenerContainer> containers = new ArrayList<>();

    @BeforeAll
    static void connect() {
        consumerFactory = RabbitTestSupport.connectionFactory();
        probeFactory = RabbitTestSupport.connectionFactory();
        probe = new RabbitTemplate(probeFactory);
    }

    @AfterAll
    static void disconnect() {
        consumerFactory.destroy();
        probeFactory.destroy();
    }

    @BeforeEach
    void declareAndEmpty() {
        admin = RabbitTestSupport.declareTopology(probeFactory);
    }

    @AfterEach
    void stopContainers() {
        stopAll();
    }

    private void stopAll() {
        for (SimpleMessageListenerContainer container : containers) {
            container.stop();
            container.destroy();
        }
        containers.clear();
    }

    private static ConsumerProperties properties(int attempts) {
        return new ConsumerProperties(true, attempts, Duration.ofMillis(1), Duration.ofSeconds(10));
    }

    private SimpleMessageListenerContainer begin(SimpleMessageListenerContainer container) {
        container.afterPropertiesSet();
        if (container.isAutoStartup()) {
            container.start();
        }
        containers.add(container);
        return container;
    }

    private SimpleMessageListenerContainer startSignals(SignalHandler handler, ConsumerProperties properties) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        if (handler != null) {
            beans.addBean("handler", handler);
        }
        return begin(new ConsumerConfig().signalConsumerContainer(consumerFactory, NAMES, properties,
                beans.getBeanProvider(SignalHandler.class)));
    }

    private static String valid(String eventId) {
        return "{\"schemaVersion\":1,\"eventId\":\"" + eventId + "\",\"tenantId\":\"" + TENANT
                + "\",\"eventType\":\"LOGIN\",\"note\":\"" + SECRET + "\"}";
    }

    private static void publish(String messageId, String body) {
        Message message = MessageBuilder.withBody(body.getBytes(StandardCharsets.UTF_8))
                .setContentType("application/json").setMessageId(messageId).build();
        probe.send(RabbitTopologyConfig.SIGNALS_EXCHANGE, "signals.login", message);
    }

    private static long count(String queue) {
        return admin.getQueueInfo(queue).getMessageCount();
    }

    private static String reasonOf(Message message) {
        Object header = message.getMessageProperties().getHeaders().get("x-death");
        if (header instanceof List<?> deaths && !deaths.isEmpty() && deaths.get(0) instanceof Map<?, ?> first) {
            return String.valueOf(first.get("reason"));
        }
        return "none";
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(WAIT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("a handled message is acked: after the container stops, both queues are empty")
    void successAcks() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        String id = UUID.randomUUID().toString();
        startSignals(m -> seen.add(m.eventId().value()), properties(3));

        publish(id, valid(id));

        assertThat(RabbitTestSupport.waitFor(() -> seen.contains(id), WAIT)).isTrue();
        stopAll();
        assertThat(count(NAMES.queue())).isZero();
        assertThat(count(NAMES.deadLetterQueue())).isZero();
    }

    @Test
    @DisplayName("a malformed body ends in the dead-letter queue with the reason rejected")
    void aMalformedBodyIsDeadLettered() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        startSignals(m -> calls.incrementAndGet(), properties(3));

        publish(UUID.randomUUID().toString(), "not json");

        assertThat(RabbitTestSupport.waitFor(() -> count(NAMES.deadLetterQueue()) == 1, WAIT)).isTrue();
        Message dead = probe.receive(NAMES.deadLetterQueue(), WAIT.toMillis());
        assertThat(dead).isNotNull();
        assertThat(reasonOf(dead)).isEqualTo("rejected");
        assertThat(calls).hasValue(0);
        assertThat(count(NAMES.queue())).isZero();
    }

    @Test
    @DisplayName("an id mismatch is malformed and ends in the dead-letter queue without calling the handler")
    void anIdMismatchIsDeadLettered() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        startSignals(m -> calls.incrementAndGet(), properties(3));
        String id = UUID.randomUUID().toString();

        publish(UUID.randomUUID().toString(), valid(id));

        assertThat(RabbitTestSupport.waitFor(() -> count(NAMES.deadLetterQueue()) == 1, WAIT)).isTrue();
        assertThat(calls).hasValue(0);
    }

    @Test
    @DisplayName("two retryable failures then success: three calls, acked, nothing dead-lettered")
    void retriesThenSuccess() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        startSignals(m -> {
            if (calls.incrementAndGet() < 3) {
                throw new SignalHandlingException("try again", true);
            }
        }, properties(3));
        String id = UUID.randomUUID().toString();

        publish(id, valid(id));

        assertThat(RabbitTestSupport.waitFor(() -> calls.get() == 3, WAIT)).isTrue();
        stopAll();
        assertThat(calls).hasValue(3);
        assertThat(count(NAMES.queue())).isZero();
        assertThat(count(NAMES.deadLetterQueue())).isZero();
    }

    @Test
    @DisplayName("a retryable failure every time ends in the dead-letter queue after exactly three attempts")
    void retriesAreExhausted() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        startSignals(m -> {
            calls.incrementAndGet();
            throw new SignalHandlingException("try again", true);
        }, properties(3));
        String id = UUID.randomUUID().toString();

        publish(id, valid(id));

        assertThat(RabbitTestSupport.waitFor(() -> count(NAMES.deadLetterQueue()) == 1, WAIT)).isTrue();
        assertThat(calls).hasValue(3);
    }

    @Test
    @DisplayName("a non-retryable failure ends in the dead-letter queue after one attempt")
    void aNonRetryableFailureIsDeadLettered() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        startSignals(m -> {
            calls.incrementAndGet();
            throw new SignalHandlingException("no", false);
        }, properties(3));
        String id = UUID.randomUUID().toString();

        publish(id, valid(id));

        assertThat(RabbitTestSupport.waitFor(() -> count(NAMES.deadLetterQueue()) == 1, WAIT)).isTrue();
        assertThat(calls).hasValue(1);
    }

    @Test
    @DisplayName("without a SignalHandler the consumer is inert: one WARN, no consumer, the queue keeps its message")
    void withoutAHandlerTheConsumerIsInert() throws Exception {
        ListAppender<ILoggingEvent> logs = RabbitTestSupport.capture(ConsumerConfig.class);
        try {
            SimpleMessageListenerContainer container = startSignals(null, properties(3));
            String id = UUID.randomUUID().toString();

            publish(id, valid(id));

            assertThat(RabbitTestSupport.waitFor(() -> count(NAMES.queue()) == 1, WAIT)).isTrue();
            Thread.sleep(1500);
            assertThat(container.isRunning()).isFalse();
            assertThat(count(NAMES.queue())).isEqualTo(1);
            assertThat(admin.getQueueInfo(NAMES.queue()).getConsumerCount()).isZero();
            assertThat(count(NAMES.deadLetterQueue())).isZero();
            assertThat(RabbitTestSupport.messages(logs, Level.WARN)).hasSize(1);
        } finally {
            RabbitTestSupport.release(ConsumerConfig.class, logs);
        }
    }

    @Test
    @DisplayName("two SignalHandler beans, one of them primary: the consumer is inert, one WARN, the queue keeps "
            + "its message")
    void twoHandlersMakeTheConsumerInert() throws Exception {
        ListAppender<ILoggingEvent> logs = RabbitTestSupport.capture(ConsumerConfig.class);
        AtomicInteger calls = new AtomicInteger();
        SignalHandler primary = m -> calls.incrementAndGet();
        SignalHandler other = m -> calls.incrementAndGet();
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        try {
            context.registerBean("connectionFactory", CachingConnectionFactory.class,
                    () -> RabbitTestSupport.connectionFactory());
            context.registerBean("primaryHandler", SignalHandler.class, () -> primary,
                    definition -> definition.setPrimary(true));
            context.registerBean("otherHandler", SignalHandler.class, () -> other);
            context.register(RabbitTopologyConfig.class, ConsumerConfig.class);
            context.refresh();
            String id = UUID.randomUUID().toString();

            publish(id, valid(id));

            assertThat(RabbitTestSupport.waitFor(() -> count(NAMES.queue()) == 1, WAIT)).isTrue();
            Thread.sleep(1500);
            assertThat(context.getBean("signalConsumerContainer", SimpleMessageListenerContainer.class).isRunning())
                    .isFalse();
            assertThat(count(NAMES.queue())).isEqualTo(1);
            assertThat(admin.getQueueInfo(NAMES.queue()).getConsumerCount()).isZero();
            assertThat(calls).hasValue(0);
            assertThat(RabbitTestSupport.messages(logs, Level.WARN)).hasSize(1);
        } finally {
            context.close();
            RabbitTestSupport.release(ConsumerConfig.class, logs);
        }
    }

    @Test
    @DisplayName("acknowledge mode is MANUAL and prefetch is 10: with a blocked handler 5 of 15 messages stay ready")
    void prefetchIsTenWithManualAck() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger handled = new AtomicInteger();
        SimpleMessageListenerContainer container = startSignals(m -> {
            awaitQuietly(release);
            handled.incrementAndGet();
        }, properties(3));
        assertThat(container.getAcknowledgeMode()).isEqualTo(AcknowledgeMode.MANUAL);

        for (int i = 0; i < 15; i++) {
            String id = UUID.randomUUID().toString();
            publish(id, valid(id));
        }

        assertThat(RabbitTestSupport.waitFor(() -> count(NAMES.queue()) == 5, WAIT))
                .as("10 delivered and unacked, 5 still ready").isTrue();
        release.countDown();
        assertThat(RabbitTestSupport.waitFor(() -> handled.get() == 15, WAIT)).isTrue();
        stopAll();
        assertThat(count(NAMES.queue())).isZero();
    }

    @Test
    @DisplayName("a message in flight when the connection closes is redelivered: the handler sees it a second time")
    void aMessageInFlightIsRedelivered() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        startSignals(m -> {
            if (calls.incrementAndGet() == 1) {
                awaitQuietly(release);
            }
        }, properties(3));
        String id = UUID.randomUUID().toString();

        publish(id, valid(id));
        assertThat(RabbitTestSupport.waitFor(() -> calls.get() == 1, FIRST_DELIVERY_WAIT)).isTrue();
        consumerFactory.resetConnection();
        // The handler runs on the consumer thread, which is also the thread that notices the lost connection, so
        // the second delivery can only come after the first handler returns. A late ack on the closed channel is
        // expected noise.
        release.countDown();

        assertThat(RabbitTestSupport.waitFor(() -> calls.get() >= 2, REDELIVERY_WAIT))
                .as("the second delivery").isTrue();
        stopAll();
        assertThat(count(NAMES.queue())).isZero();
        assertThat(count(NAMES.deadLetterQueue())).isZero();
    }

    @Test
    @DisplayName("the dead-letter consumer logs the reason and ids but not the payload, and empties the queue")
    void theDeadLetterConsumerLogsAndAcks() throws Exception {
        ListAppender<ILoggingEvent> logs = RabbitTestSupport.capture(DeadLetterConsumer.class);
        try {
            startSignals(m -> { }, properties(3));
            begin(new ConsumerConfig().deadLetterConsumerContainer(consumerFactory, NAMES, properties(3)));
            String id = UUID.randomUUID().toString();

            publish(id, valid(id).replace("LOGIN", "NOPE"));

            assertThat(RabbitTestSupport.waitFor(() -> RabbitTestSupport.messages(logs, Level.ERROR).size() == 1,
                    WAIT)).isTrue();
            String line = RabbitTestSupport.messages(logs, Level.ERROR).get(0);
            assertThat(line).contains("reason=rejected").contains(id).contains(TENANT).doesNotContain(SECRET);
            stopAll();
            assertThat(count(NAMES.deadLetterQueue())).isZero();
            assertThat(count(NAMES.queue())).isZero();
        } finally {
            RabbitTestSupport.release(DeadLetterConsumer.class, logs);
        }
    }
}