package com.trustguard.infrastructure.messaging;

import java.time.Duration;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/** B-011d (Rulings 2, 166): defaults, the ttl range, and no clash with the consumer prefix. */
class DedupePropertiesTest {

    private static final String PREFIX = "trustguard.messaging.consumer.dedupe.";

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties({ConsumerProperties.class, DedupeProperties.class})
    static class PropertiesConfig {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfig.class);

    static Stream<Arguments> invalidTtls() {
        return Stream.of(Arguments.of("59s"), Arguments.of("8d"), Arguments.of("-7s"), Arguments.of("0s"));
    }

    @Test
    @DisplayName("the defaults are enabled with a 24 hour ttl")
    void defaultsApply() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            DedupeProperties properties = context.getBean(DedupeProperties.class);
            assertThat(properties.enabled()).isTrue();
            assertThat(properties.ttl()).isEqualTo(Duration.ofHours(24));
        });
    }

    @Test
    @DisplayName("the limits bind: one minute and seven days; enabled can be turned off")
    void theLimitsBind() {
        runner.withPropertyValues(PREFIX + "ttl=1m", PREFIX + "enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(DedupeProperties.class).enabled()).isFalse();
            assertThat(context.getBean(DedupeProperties.class).ttl()).isEqualTo(Duration.ofMinutes(1));
        });
        runner.withPropertyValues(PREFIX + "ttl=7d").run(context ->
                assertThat(context.getBean(DedupeProperties.class).ttl()).isEqualTo(Duration.ofDays(7)));
    }

    @ParameterizedTest(name = "ttl={0}")
    @MethodSource("invalidTtls")
    @DisplayName("an out-of-range ttl stops startup, names the property and never shows the value")
    void invalidTtlsStopStartup(String value) {
        runner.withPropertyValues(PREFIX + "ttl=" + value).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(PREFIX + "ttl").hasMessageNotContaining(value);
        });
    }

    @Test
    @DisplayName("the nested dedupe block does not disturb the consumer properties")
    void theNestedBlockBindsBesideTheConsumerProperties() {
        runner.withPropertyValues("trustguard.messaging.consumer.max-attempts=2", PREFIX + "ttl=2h")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(ConsumerProperties.class).maxAttempts()).isEqualTo(2);
                    assertThat(context.getBean(DedupeProperties.class).ttl()).isEqualTo(Duration.ofHours(2));
                });
    }
}