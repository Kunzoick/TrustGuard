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

/** B-011c AC 2 (Rulings 2, 158, 161, 162): defaults, ranges and the longest total retry delay. */
class ConsumerPropertiesTest {

    private static final String PREFIX = "trustguard.messaging.consumer.";
    private static final String MAX_ATTEMPTS = "max-attempts";
    private static final String BACKOFF_BASE = "backoff-base";
    private static final String SHUTDOWN_TIMEOUT = "shutdown-timeout";

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ConsumerProperties.class)
    static class PropertiesConfig {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfig.class);

    static Stream<Arguments> invalidValues() {
        return Stream.of(
                Arguments.of(MAX_ATTEMPTS, "-7"), Arguments.of(MAX_ATTEMPTS, "99"),
                Arguments.of(BACKOFF_BASE, "-3s"), Arguments.of(BACKOFF_BASE, "2h"),
                Arguments.of(BACKOFF_BASE, "500us"),
                Arguments.of(SHUTDOWN_TIMEOUT, "-7s"), Arguments.of(SHUTDOWN_TIMEOUT, "2h"));
    }

    static Stream<Arguments> zeroValues() {
        return Stream.of(Arguments.of(MAX_ATTEMPTS, "0"), Arguments.of(BACKOFF_BASE, "0s"),
                Arguments.of(SHUTDOWN_TIMEOUT, "0s"));
    }

    static Stream<Arguments> validCombinations() {
        return Stream.of(Arguments.of("3", "100ms"), Arguments.of("10", "5ms"), Arguments.of("2", "5s"),
                Arguments.of("1", "5s"), Arguments.of("3", "1666ms"));
    }

    static Stream<Arguments> combinationsOverTheLimit() {
        return Stream.of(Arguments.of("10", "100ms"), Arguments.of("3", "1667ms"), Arguments.of("4", "1s"));
    }

    @Test
    @DisplayName("the defaults are enabled, 3 attempts, 100 ms, a 10 s shutdown wait")
    void defaultsApply() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            ConsumerProperties properties = context.getBean(ConsumerProperties.class);
            assertThat(properties.enabled()).isTrue();
            assertThat(properties.maxAttempts()).isEqualTo(3);
            assertThat(properties.backoffBase()).isEqualTo(Duration.ofMillis(100));
            assertThat(properties.shutdownTimeout()).isEqualTo(Duration.ofSeconds(10));
        });
    }

    @Test
    @DisplayName("enabled can be turned off")
    void enabledCanBeTurnedOff() {
        runner.withPropertyValues(PREFIX + "enabled=false").run(context ->
                assertThat(context.getBean(ConsumerProperties.class).enabled()).isFalse());
    }

    @ParameterizedTest(name = "{0}={1}")
    @MethodSource("invalidValues")
    @DisplayName("an out-of-range value stops startup, names the property and never shows the value")
    void invalidValuesStopStartup(String property, String value) {
        runner.withPropertyValues(PREFIX + property + "=" + value).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(PREFIX + property).hasMessageNotContaining(value);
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
    @MethodSource("validCombinations")
    @DisplayName("combinations whose total retry delay is at most five seconds bind, including the limit")
    void validCombinationsBind(String attempts, String base) {
        runner.withPropertyValues(PREFIX + MAX_ATTEMPTS + "=" + attempts, PREFIX + BACKOFF_BASE + "=" + base)
                .run(context -> assertThat(context).hasNotFailed());
    }

    @ParameterizedTest(name = "{0} attempts, base {1}")
    @MethodSource("combinationsOverTheLimit")
    @DisplayName("a total retry delay above five seconds stops startup, names both properties, shows no value")
    void combinationsOverTheLimitStopStartup(String attempts, String base) {
        runner.withPropertyValues(PREFIX + MAX_ATTEMPTS + "=" + attempts, PREFIX + BACKOFF_BASE + "=" + base)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining(PREFIX + MAX_ATTEMPTS)
                            .hasMessageContaining(PREFIX + BACKOFF_BASE)
                            .hasMessageNotContaining(attempts).hasMessageNotContaining(base);
                });
    }

    @Test
    @DisplayName("the delay doubles from the base: 100 ms, 200 ms; a failure number below 1 is rejected")
    void theDelayDoubles() {
        ConsumerProperties properties = new ConsumerProperties(true, 3, Duration.ofMillis(100), Duration.ofSeconds(10));

        assertThat(properties.delayAfterFailure(1)).isEqualTo(Duration.ofMillis(100));
        assertThat(properties.delayAfterFailure(2)).isEqualTo(Duration.ofMillis(200));
        assertThatThrownBy(() -> properties.delayAfterFailure(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the constructor applies the same rules")
    void theConstructorValidates() {
        assertThatThrownBy(() -> new ConsumerProperties(true, 0, Duration.ofMillis(100), Duration.ofSeconds(10)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ConsumerProperties(true, 3, null, Duration.ofSeconds(10)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ConsumerProperties(true, 3, Duration.ofNanos(1_500_000), Duration.ofSeconds(10)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ConsumerProperties(true, 3, Duration.ofMillis(100), null))
                .isInstanceOf(IllegalStateException.class);
    }
}