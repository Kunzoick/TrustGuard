package com.trustguard.infrastructure.messaging;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** B-011b AC 3 (Rulings 2, 146, 155): defaults, byte length, reserved prefix, and clashing names. */
class MessagingPropertiesTest {

    private static final String PREFIX = "trustguard.messaging.";
    private static final String SIGNALS_EXCHANGE = "trustguard.signals";

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties(MessagingProperties.class)
    static class PropertiesConfig {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfig.class);

    @Test
    @DisplayName("the defaults are the Ruling 146 names")
    void defaultsApply() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            MessagingProperties properties = context.getBean(MessagingProperties.class);
            assertThat(properties.queue()).isEqualTo("trustguard.signals.events");
            assertThat(properties.deadLetterExchange()).isEqualTo("trustguard.signals.dlx");
            assertThat(properties.deadLetterQueue()).isEqualTo("trustguard.signals.events.dlq");
        });
    }

    @Test
    @DisplayName("configured names bind")
    void configuredNamesBind() {
        runner.withPropertyValues(PREFIX + "queue=q.main", PREFIX + "dead-letter-queue=q.dead",
                PREFIX + "dead-letter-exchange=x.dead").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(MessagingProperties.class).queue()).isEqualTo("q.main");
        });
    }

    @ParameterizedTest(name = "{0} blank")
    @ValueSource(strings = {"queue", "dead-letter-exchange", "dead-letter-queue"})
    @DisplayName("a blank name stops startup and names the property")
    void aBlankNameStopsStartup(String property) {
        runner.withPropertyValues(PREFIX + property + "=   ").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(PREFIX + property);
        });
    }

    @ParameterizedTest(name = "{0}: 255 ASCII bytes")
    @ValueSource(strings = {"queue", "dead-letter-exchange", "dead-letter-queue"})
    @DisplayName("a name of exactly 255 ASCII bytes binds")
    void aNameOf255BytesBinds(String property) {
        String name = "q".repeat(255);
        runner.withPropertyValues(PREFIX + property + "=" + name).run(context -> assertThat(context).hasNotFailed());
    }

    @ParameterizedTest(name = "{0}: 200 two-byte characters")
    @ValueSource(strings = {"queue", "dead-letter-exchange", "dead-letter-queue"})
    @DisplayName("200 characters of two bytes each (400 bytes) stop startup: the limit is bytes, not characters")
    void aNameOver255BytesStopsStartup(String property) {
        String name = "\u00e9".repeat(200);
        runner.withPropertyValues(PREFIX + property + "=" + name).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(PREFIX + property).hasMessageNotContaining(name);
        });
    }

    @ParameterizedTest(name = "{0}: 256 ASCII bytes")
    @ValueSource(strings = {"queue", "dead-letter-exchange", "dead-letter-queue"})
    @DisplayName("256 ASCII bytes stop startup")
    void aNameOf256BytesStopsStartup(String property) {
        String name = "q".repeat(256);
        runner.withPropertyValues(PREFIX + property + "=" + name).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(PREFIX + property).hasMessageNotContaining(name);
        });
    }

    @ParameterizedTest(name = "{0}=amq.x")
    @ValueSource(strings = {"queue", "dead-letter-exchange", "dead-letter-queue"})
    @DisplayName("a name with the broker-reserved prefix stops startup, names the property and hides the value")
    void aReservedPrefixStopsStartup(String property) {
        runner.withPropertyValues(PREFIX + property + "=amq.x").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(PREFIX + property).hasMessageNotContaining("amq.x");
        });
    }

    @Test
    @DisplayName("the dead-letter exchange must differ from the signals exchange")
    void theDeadLetterExchangeMustDifferFromTheSignalsExchange() {
        runner.withPropertyValues(PREFIX + "dead-letter-exchange=" + SIGNALS_EXCHANGE).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(PREFIX + "dead-letter-exchange")
                    .hasMessageNotContaining(SIGNALS_EXCHANGE);
        });
    }

    @Test
    @DisplayName("the main queue and the dead-letter queue must differ; the message names both properties")
    void theQueuesMustDiffer() {
        runner.withPropertyValues(PREFIX + "queue=same.name", PREFIX + "dead-letter-queue=same.name")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining(PREFIX + "queue")
                            .hasMessageContaining(PREFIX + "dead-letter-queue")
                            .hasMessageNotContaining("same.name");
                });
    }
}