package com.trustguard.infrastructure.messaging;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.trustguard.shared.domain.EventId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.enums.EventType;
import com.trustguard.shared.messaging.SignalMessage;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import static org.assertj.core.api.Assertions.assertThat;

/** B-011d AC 3 (Rulings 118, 166): the Redis store against a real Redis, and with Redis unreachable. */
class RedisProcessedEventStoreIntegrationTest {

    private static final String CLASS_NAME_LINE = ".*exception=[A-Za-z]+Exception";

    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate template;

    @BeforeAll
    static void connect() {
        factory = RedisTestSupport.connectionFactory();
        template = new StringRedisTemplate(factory);
    }

    @AfterAll
    static void disconnect() {
        factory.destroy();
    }

    private static SignalMessage message() {
        return new SignalMessage(new EventId(UUID.randomUUID().toString()),
                new TenantId(UUID.randomUUID().toString()), EventType.LOGIN, "{}");
    }

    private static String key(SignalMessage message) {
        return message.tenantId().value() + ":consumed:" + message.eventId().value();
    }

    private static RedisProcessedEventStore store(Duration ttl) {
        return new RedisProcessedEventStore(template, new DedupeProperties(true, ttl));
    }

    @Test
    @DisplayName("the marker has the tenant prefix, the value 1 and a ttl between 1 and 86400 seconds")
    void theMarkerHasTheTenantPrefixAndATtl() {
        SignalMessage message = message();
        RedisProcessedEventStore store = store(Duration.ofHours(24));
        assertThat(store.isProcessed(message)).isFalse();

        store.markProcessed(message);

        assertThat(store.isProcessed(message)).isTrue();
        assertThat(template.opsForValue().get(key(message))).isEqualTo("1");
        assertThat(key(message)).startsWith(message.tenantId().value() + ":");
        assertThat(template.getExpire(key(message))).isBetween(1L, 86_400L);
    }

    @Test
    @DisplayName("a second marker leaves the first one and its ttl")
    void aSecondMarkerLeavesTheFirst() {
        SignalMessage message = message();

        store(Duration.ofHours(1)).markProcessed(message);
        store(Duration.ofHours(2)).markProcessed(message);

        assertThat(template.getExpire(key(message))).isBetween(1L, 3_600L);
    }

    @Test
    @DisplayName("another tenant with the same event id has no marker")
    void anotherTenantHasNoMarker() {
        SignalMessage message = message();
        store(Duration.ofHours(1)).markProcessed(message);
        SignalMessage other = new SignalMessage(message.eventId(), new TenantId(UUID.randomUUID().toString()),
                EventType.LOGIN, "{}");

        assertThat(store(Duration.ofHours(1)).isProcessed(other)).isFalse();
    }

    @Test
    @DisplayName("with Redis unreachable both methods fail open, nothing throws, and each WARN shows a class name "
            + "and no id or key")
    void anUnreachableRedisFailsOpen() {
        LettuceConnectionFactory down = RedisTestSupport.unreachableFactory();
        ListAppender<ILoggingEvent> logs = RabbitTestSupport.capture(RedisProcessedEventStore.class);
        try {
            RedisProcessedEventStore offline = new RedisProcessedEventStore(new StringRedisTemplate(down),
                    new DedupeProperties(true, Duration.ofHours(1)));
            SignalMessage message = message();

            assertThat(offline.isProcessed(message)).isFalse();
            offline.markProcessed(message);

            List<String> warnings = RabbitTestSupport.messages(logs, Level.WARN);
            assertThat(warnings).hasSize(2).allSatisfy(line -> assertThat(line).matches(CLASS_NAME_LINE));
            assertThat(String.join("\n", warnings)).doesNotContain(message.eventId().value())
                    .doesNotContain(message.tenantId().value()).doesNotContain(":consumed:");
        } finally {
            RabbitTestSupport.release(RedisProcessedEventStore.class, logs);
            down.destroy();
        }
    }
}