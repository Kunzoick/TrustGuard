package com.trustguard.infrastructure.messaging;

import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.Scheduled;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-011b AC 3 and B-011d Ruling 168a (Rulings 2, 148, 149 as amended, 153): defaults, ranges, combinations (the
 * deadline plus the confirm timeout is at most 25 seconds) and the pinned poll delay.
 */
class OutboxPollerPropertiesTest {

    private static final String PREFIX = "trustguard.outbox.poller.";
    private static final String POLL_DELAY = "poll-delay";
    private static final String CONFIRM_TIMEOUT = "confirm-timeout";
    private static final String BATCH_DEADLINE = "batch-deadline";
    private static final String MAX_POLL_BACKOFF = "max-poll-backoff";

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties(OutboxPollerProperties.class)
    static class PropertiesConfig {
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfig.class);

    static Stream<Arguments> invalidValues() {
        return Stream.of(
                Arguments.of(POLL_DELAY, "-7s"), Arguments.of(POLL_DELAY, "2h"),
                Arguments.of(CONFIRM_TIMEOUT, "-7s"), Arguments.of(CONFIRM_TIMEOUT, "2h"),
                Arguments.of(BATCH_DEADLINE, "-7s"), Arguments.of(BATCH_DEADLINE, "2h"),
                Arguments.of(MAX_POLL_BACKOFF, "-7s"), Arguments.of(MAX_POLL_BACKOFF, "3h"));
    }

    static Stream<Arguments> zeroValues() {
        return Stream.of(Arguments.of(POLL_DELAY), Arguments.of(CONFIRM_TIMEOUT), Arguments.of(BATCH_DEADLINE),
                Arguments.of(MAX_POLL_BACKOFF));
    }

    @Test
    @DisplayName("the defaults are 1 s, 5 s, 20 s and 30 s")
    void defaultsApply() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            OutboxPollerProperties properties = context.getBean(OutboxPollerProperties.class);
            assertThat(properties.pollDelay()).isEqualTo(Duration.ofSeconds(1));
            assertThat(properties.confirmTimeout()).isEqualTo(Duration.ofSeconds(5));
            assertThat(properties.batchDeadline()).isEqualTo(Duration.ofSeconds(20));
            assertThat(properties.maxPollBackoff()).isEqualTo(Duration.ofSeconds(30));
        });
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

    @ParameterizedTest(name = "{0}=0s")
    @MethodSource("zeroValues")
    @DisplayName("zero stops startup and names the property")
    void zeroStopsStartup(String property) {
        runner.withPropertyValues(PREFIX + property + "=0s").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(PREFIX + property);
        });
    }

    @Test
    @DisplayName("a confirm timeout equal to or above the batch deadline stops startup; below binds")
    void theConfirmTimeoutMustBeBelowTheDeadline() {
        runner.withPropertyValues(PREFIX + CONFIRM_TIMEOUT + "=10s", PREFIX + BATCH_DEADLINE + "=10s")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining(PREFIX + CONFIRM_TIMEOUT)
                            .hasMessageContaining(PREFIX + BATCH_DEADLINE).hasMessageNotContaining("10s");
                });
        runner.withPropertyValues(PREFIX + CONFIRM_TIMEOUT + "=9s", PREFIX + BATCH_DEADLINE + "=10s")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("deadline 20 s plus confirm timeout 5 s (twenty-five seconds, the defaults) binds")
    void twentyFiveSecondsBind() {
        runner.withPropertyValues(PREFIX + BATCH_DEADLINE + "=20s", PREFIX + CONFIRM_TIMEOUT + "=5s")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("deadline 21 s plus confirm timeout 5 s stops startup, names both properties, shows no value")
    void twentySixSecondsFail() {
        runner.withPropertyValues(PREFIX + BATCH_DEADLINE + "=21s", PREFIX + CONFIRM_TIMEOUT + "=5s")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining(PREFIX + BATCH_DEADLINE)
                            .hasMessageContaining(PREFIX + CONFIRM_TIMEOUT)
                            .hasMessageNotContaining("21s").hasMessageNotContaining("5s");
                });
    }

    @Test
    @DisplayName("deadline 30 s plus confirm timeout 20 s, the old fifty-second case, now stops startup")
    void theOldFiftySecondCaseNowFails() {
        runner.withPropertyValues(PREFIX + BATCH_DEADLINE + "=30s", PREFIX + CONFIRM_TIMEOUT + "=20s")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining(PREFIX + BATCH_DEADLINE)
                            .hasMessageContaining(PREFIX + CONFIRM_TIMEOUT)
                            .hasMessageNotContaining("30s").hasMessageNotContaining("20s");
                });
    }

    @Test
    @DisplayName("a maximum poll backoff below the poll delay stops startup")
    void theBackoffCapMustNotBeBelowThePollDelay() {
        runner.withPropertyValues(PREFIX + POLL_DELAY + "=5s", PREFIX + MAX_POLL_BACKOFF + "=2s")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining(PREFIX + MAX_POLL_BACKOFF)
                            .hasMessageContaining(PREFIX + POLL_DELAY);
                });
    }

    @Test
    @DisplayName("the poll delay in application.yml equals the record default, so the two cannot drift")
    void theYamlPollDelayEqualsTheRecordDefault() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties fromFile = yaml.getObject();
        assertThat(fromFile).as("application.yml was read").isNotNull();
        assertThat(fromFile.getProperty(PREFIX + POLL_DELAY)).as("poll-delay is set in application.yml").isNotNull();

        OutboxPollerProperties resolved = new Binder(new MapConfigurationPropertySource(fromFile))
                .bindOrCreate("trustguard.outbox.poller", OutboxPollerProperties.class);
        OutboxPollerProperties defaults = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("trustguard.outbox.poller", OutboxPollerProperties.class);

        assertThat(resolved.pollDelay()).isEqualTo(defaults.pollDelay());
    }

    @Test
    @DisplayName("the poller uses a fixed delay on that placeholder, never a fixed rate")
    void theAnnotationUsesAFixedDelay() throws Exception {
        Scheduled scheduled = OutboxPoller.class.getMethod("poll").getAnnotation(Scheduled.class);

        assertThat(scheduled.fixedDelayString()).isEqualTo("${trustguard.outbox.poller.poll-delay}");
        assertThat(scheduled.fixedRate()).isEqualTo(-1L);
        assertThat(scheduled.fixedRateString()).isEmpty();
    }
}