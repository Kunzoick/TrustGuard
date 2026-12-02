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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B-011a AC 4 (Rulings 2, 91 pattern and 152): defaults, and every out-of-range value or combination stops startup
 * with a message that names the property and never contains the configured value.
 */
class OutboxPropertiesTest {

    private static final String PREFIX = "trustguard.outbox.";
    private static final String MAX_ATTEMPTS = "max-attempts";
    private static final String BACKOFF_BASE = "backoff-base";
    private static final String BATCH_SIZE = "batch-size";

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties(OutboxProperties.class)
    static class PropertiesConfig {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfig.class);

    /** Values whose text cannot appear in the allowed-range part of the message. */
    static Stream<Arguments> distinctiveInvalidValues() {
        return Stream.of(
                Arguments.of(MAX_ATTEMPTS, "-7"), Arguments.of(MAX_ATTEMPTS, "999"),
                Arguments.of(BACKOFF_BASE, "-3s"), Arguments.of(BACKOFF_BASE, "2h"),
                Arguments.of(BACKOFF_BASE, "500us"), Arguments.of(BACKOFF_BASE, "1500us"),
                Arguments.of(BATCH_SIZE, "-7"), Arguments.of(BATCH_SIZE, "9999"));
    }

    static Stream<Arguments> zeroValues() {
        return Stream.of(Arguments.of(MAX_ATTEMPTS, "0"), Arguments.of(BACKOFF_BASE, "0s"),
                Arguments.of(BATCH_SIZE, "0"));
    }

    /** Pairs whose longest retry delay is at most one hour (Ruling 152). */
    static Stream<Arguments> validCombinations() {
        return Stream.of(
                Arguments.of("20", "1ms"),
                Arguments.of("7", "1m"),
                Arguments.of("8", "56250ms"),
                Arguments.of("12", "2s"),
                Arguments.of("2", "1m"),
                Arguments.of("1", "1m"));
    }

    /** Pairs whose longest retry delay is above one hour (Ruling 152). */
    static Stream<Arguments> combinationsOverTheLimit() {
        return Stream.of(
                Arguments.of("20", "1m"),
                Arguments.of("8", "56251ms"),
                Arguments.of("13", "2s"));
    }

    @Test
    @DisplayName("the defaults are 5 attempts, a 2 second backoff base and a batch size of 20")
    void defaultsApply() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            OutboxProperties properties = context.getBean(OutboxProperties.class);
            assertThat(properties.maxAttempts()).isEqualTo(5);
            assertThat(properties.backoffBase()).isEqualTo(Duration.ofSeconds(2));
            assertThat(properties.batchSize()).isEqualTo(20);
        });
    }

    @Test
    @DisplayName("the largest batch size, 500, binds")
    void largestBatchSizeBinds() {
        runner.withPropertyValues(PREFIX + BATCH_SIZE + "=500").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(OutboxProperties.class).batchSize()).isEqualTo(500);
        });
    }

    @ParameterizedTest(name = "{0} attempts, base {1}")
    @MethodSource("validCombinations")
    @DisplayName("combinations whose longest retry delay is at most one hour bind, including the exact limit")
    void validCombinationsBind(String attempts, String base) {
        runner.withPropertyValues(PREFIX + MAX_ATTEMPTS + "=" + attempts, PREFIX + BACKOFF_BASE + "=" + base)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(OutboxProperties.class).maxAttempts())
                            .isEqualTo(Integer.parseInt(attempts));
                });
    }

    @Test
    @DisplayName("one millisecond, the smallest whole-millisecond value, binds")
    void oneMillisecondBinds() {
        runner.withPropertyValues(PREFIX + BACKOFF_BASE + "=1ms").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(OutboxProperties.class).backoffBase()).isEqualTo(Duration.ofMillis(1));
        });
    }

    @ParameterizedTest(name = "{0}={1}")
    @MethodSource("distinctiveInvalidValues")
    @DisplayName("out-of-range values stop startup, name the property and never show the value")
    void invalidValuesStopStartup(String property, String value) {
        runner.withPropertyValues(PREFIX + property + "=" + value).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(PREFIX + property)
                    .hasMessageNotContaining(value);
        });
    }

    @ParameterizedTest(name = "{0}={1}")
    @MethodSource("zeroValues")
    @DisplayName("zero stops startup and names the property")
    void zeroStopsStartup(String property, String value) {
        runner.withPropertyValues(PREFIX + property + "=" + value).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(PREFIX + property);
        });
    }

    @ParameterizedTest(name = "{0} attempts, base {1}")
    @MethodSource("combinationsOverTheLimit")
    @DisplayName("a longest retry delay above one hour stops startup, names both properties, shows no value")
    void combinationsOverTheLimitStopStartup(String attempts, String base) {
        runner.withPropertyValues(PREFIX + MAX_ATTEMPTS + "=" + attempts, PREFIX + BACKOFF_BASE + "=" + base)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining(PREFIX + MAX_ATTEMPTS)
                            .hasMessageContaining(PREFIX + BACKOFF_BASE)
                            .hasMessageNotContaining(attempts)
                            .hasMessageNotContaining(base);
                });
    }

    @Test
    @DisplayName("the constructor applies the same rules, including the whole-millisecond rule")
    void theConstructorValidates() {
        assertThatThrownBy(() -> new OutboxProperties(0, Duration.ofSeconds(2), 20))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(PREFIX + MAX_ATTEMPTS);
        assertThatThrownBy(() -> new OutboxProperties(5, null, 20))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(PREFIX + BACKOFF_BASE);
        assertThatThrownBy(() -> new OutboxProperties(5, Duration.ofNanos(500_000), 20))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(PREFIX + BACKOFF_BASE);
        assertThatThrownBy(() -> new OutboxProperties(5, Duration.ofNanos(1_500_000), 20))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(PREFIX + BACKOFF_BASE);
        assertThatThrownBy(() -> new OutboxProperties(5, Duration.ofSeconds(2), 501))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining(PREFIX + BATCH_SIZE);
        assertThatThrownBy(() -> new OutboxProperties(20, Duration.ofMinutes(1), 20))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(PREFIX + MAX_ATTEMPTS).hasMessageContaining(PREFIX + BACKOFF_BASE);
    }

    @Test
    @DisplayName("the exact one hour limit is accepted and one millisecond more is not")
    void theLimitIsInclusive() {
        OutboxProperties atTheLimit = new OutboxProperties(8, Duration.ofMillis(56_250), 20);
        assertThat(atTheLimit.delayAfterFailure(7)).isEqualTo(Duration.ofHours(1));
        assertThatThrownBy(() -> new OutboxProperties(8, Duration.ofMillis(56_251), 20))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("the delay after each failure doubles from the base: 2, 4, 8, 16 seconds (Ruling 136)")
    void theDelayDoubles() {
        OutboxProperties properties = new OutboxProperties(5, Duration.ofSeconds(2), 20);
        assertThat(properties.delayAfterFailure(1)).isEqualTo(Duration.ofSeconds(2));
        assertThat(properties.delayAfterFailure(2)).isEqualTo(Duration.ofSeconds(4));
        assertThat(properties.delayAfterFailure(3)).isEqualTo(Duration.ofSeconds(8));
        assertThat(properties.delayAfterFailure(4)).isEqualTo(Duration.ofSeconds(16));
    }

    @Test
    @DisplayName("a failure number below 1 is rejected, never turned into a shift by a negative count")
    void aFailureNumberBelowOneIsRejected() {
        OutboxProperties properties = new OutboxProperties(5, Duration.ofSeconds(2), 20);
        assertThatThrownBy(() -> properties.delayAfterFailure(0)).isInstanceOf(IllegalArgumentException.class);
    }
}