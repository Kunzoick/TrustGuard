package com.trustguard.infrastructure.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.trustguard.shared.error.SignalHandlingException;
import com.trustguard.shared.messaging.SignalHandler;

import static org.assertj.core.api.Assertions.assertThat;

/** B-011d AC 4 (Rulings 159, 166): the consumer with dedupe against a real broker and a real Redis. */
class ConsumerDedupeIntegrationTest {

    private static final MessagingProperties NAMES = RabbitTestSupport.NAMES;
    private static final Duration WAIT = Duration.ofSeconds(30);
    private static final String TENANT = UUID.randomUUID().toString();
    private static final String KEY_PATTERN = TENANT + ":consumed:*";

    private static CachingConnectionFactory consumerFactory;
    private static CachingConnectionFactory probeFactory;
    private static RabbitTemplate probe;
    private static RabbitAdmin admin;
    private static LettuceConnectionFactory redisFactory;
    private static StringRedisTemplate redis;

    private final List<SimpleMessageListenerContainer> containers = new ArrayList<>();
    private final List<LettuceConnectionFactory> extraFactories = new ArrayList<>();

    @BeforeAll
    static void connect() {
        consumerFactory = RabbitTestSupport.connectionFactory();
        probeFactory = RabbitTestSupport.connectionFactory();
        probe = new RabbitTemplate(probeFactory);
        redisFactory = RedisTestSupport.connectionFactory();
        redis = new StringRedisTemplate(redisFactory);
    }

    @AfterAll
    static void disconnect() {
        consumerFactory.destroy();
        probeFactory.destroy();
        redisFactory.destroy();
    }

    @BeforeEach
    void declareAndEmpty() {
        admin = RabbitTestSupport.declareTopology(probeFactory);
        Set<String> keys = redis.keys(KEY_PATTERN);
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    @AfterEach
    void stopEverything() {
        stopAll();
        for (LettuceConnectionFactory extra : extraFactories) {
            extra.destroy();
        }
        extraFactories.clear();
    }

    private void stopAll() {
        for (SimpleMessageListenerContainer container : containers) {
            container.stop();
            container.destroy();
        }
        containers.clear();
    }

    private static ConsumerProperties properties() {
        return new ConsumerProperties(true, 3, Duration.ofMillis(1), Duration.ofSeconds(10));
    }

    private void start(SignalHandler handler, ProcessedEventStore store) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("handler", handler);
        beans.addBean("store", store);
        SimpleMessageListenerContainer container = new ConsumerConfig().signalConsumerContainer(consumerFactory,
                NAMES, properties(), new DedupeProperties(true, Duration.ofHours(1)),
                beans.getBeanProvider(SignalHandler.class), beans.getBeanProvider(ProcessedEventStore.class));
        container.afterPropertiesSet();
        container.start();
        containers.add(container);
    }

    private static ProcessedEventStore realStore() {
        return new RedisProcessedEventStore(redis, new DedupeProperties(true, Duration.ofHours(1)));
    }

    private ProcessedEventStore unreachableStore() {
        LettuceConnectionFactory down = RedisTestSupport.unreachableFactory();
        extraFactories.add(down);
        return new RedisProcessedEventStore(new StringRedisTemplate(down),
                new DedupeProperties(true, Duration.ofHours(1)));
    }

    private static String valid(String eventId) {
        return "{\"schemaVersion\":1,\"eventId\":\"" + eventId + "\",\"tenantId\":\"" + TENANT
                + "\",\"eventType\":\"LOGIN\"}";
    }

    private static void publish(String id) {
        Message message = MessageBuilder.withBody(valid(id).getBytes(StandardCharsets.UTF_8))
                .setContentType("application/json").setMessageId(id).build();
        probe.send(RabbitTopologyConfig.SIGNALS_EXCHANGE, "signals.login", message);
    }

    private static long count(String queue) {
        return admin.getQueueInfo(queue).getMessageCount();
    }

    private static int markers() {
        Set<String> keys = redis.keys(KEY_PATTERN);
        return keys == null ? 0 : keys.size();
    }

    @Test
    @DisplayName("the same message delivered twice gives one handler call and two acks; both queues end empty")
    void aDuplicateIsHandledOnce() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        start(m -> seen.add(m.eventId().value()), realStore());
        String id = UUID.randomUUID().toString();
        String sentinel = UUID.randomUUID().toString();

        publish(id);
        publish(id);
        publish(sentinel);

        assertThat(RabbitTestSupport.waitFor(() -> seen.contains(sentinel), WAIT)).isTrue();
        stopAll();
        assertThat(seen).containsExactly(id, sentinel);
        assertThat(count(NAMES.queue())).isZero();
        assertThat(count(NAMES.deadLetterQueue())).isZero();
        assertThat(markers()).isEqualTo(2);
    }

    @Test
    @DisplayName("a retryable failure then success writes exactly one marker")
    void retriesThenSuccessWriteOneMarker() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        start(m -> {
            if (calls.incrementAndGet() < 3) {
                throw new SignalHandlingException("try again", true);
            }
        }, realStore());
        String id = UUID.randomUUID().toString();

        publish(id);

        assertThat(RabbitTestSupport.waitFor(() -> calls.get() == 3 && markers() == 1, WAIT)).isTrue();
        stopAll();
        assertThat(calls).hasValue(3);
        assertThat(markers()).isEqualTo(1);
        assertThat(count(NAMES.deadLetterQueue())).isZero();
    }

    @Test
    @DisplayName("a handler that fails permanently writes no marker and the message is dead-lettered")
    void aPermanentFailureWritesNoMarker() throws Exception {
        start(m -> {
            throw new SignalHandlingException("no", false);
        }, realStore());

        publish(UUID.randomUUID().toString());

        assertThat(RabbitTestSupport.waitFor(() -> count(NAMES.deadLetterQueue()) == 1, WAIT)).isTrue();
        assertThat(markers()).isZero();
    }

    @Test
    @DisplayName("with Redis unreachable both deliveries are handled and the queues end empty")
    void anUnreachableRedisHandlesBothDeliveries() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        start(m -> calls.incrementAndGet(), unreachableStore());
        String id = UUID.randomUUID().toString();

        publish(id);
        publish(id);

        assertThat(RabbitTestSupport.waitFor(() -> calls.get() == 2, WAIT)).isTrue();
        stopAll();
        assertThat(count(NAMES.queue())).isZero();
        assertThat(count(NAMES.deadLetterQueue())).isZero();
    }
}