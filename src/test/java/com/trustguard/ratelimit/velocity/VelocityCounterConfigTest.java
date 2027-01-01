package com.trustguard.ratelimit.velocity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;

class VelocityCounterConfigTest {

    private static final int TENANT_QUOTA = 100;
    private static final int WINDOW = 3_600;
    private static final String TENANT = "tenant-a";
    private static final String EVENT = "login-failed";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(VelocityCounterConfig.class)
            .withBean(MeterRegistry.class, SimpleMeterRegistry::new);

    @Test
    void defaultBackendIsTheInMemoryCounter() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(VelocityCounter.class);
            assertThat(context).hasBean(VelocityCounterConfig.COUNTER_BEAN_NAME);
            assertThat(context.getBean(VelocityCounter.class)).isInstanceOf(InMemoryVelocityCounter.class);
        });
    }

    @Test
    void explicitMemoryBackendIsTheInMemoryCounter() {
        runner.withPropertyValues("trustguard.velocity.backend=memory")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(VelocityCounter.class))
                            .isInstanceOf(InMemoryVelocityCounter.class);
                });
    }

    @Test
    void redisBackendFailsStartupWithTheFixedMessage() {
        runner.withPropertyValues("trustguard.velocity.backend=redis")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure()
                            .rootCause()
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessage(VelocityCounterConfig.MESSAGE_REDIS_UNAVAILABLE);
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"foo", "Redis", "MEMORY", "kafka"})
    void unknownBackendFailsStartupWithTheFixedMessage(String backend) {
        runner.withPropertyValues("trustguard.velocity.backend=" + backend)
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure()
                            .rootCause()
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessage(VelocityProperties.MESSAGE_BACKEND);
                });
    }

    @Test
    void capsBelowTheFloorFailStartup() {
        runner.withPropertyValues("trustguard.velocity.max-keys=999")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure()
                            .rootCause()
                            .isInstanceOf(IllegalStateException.class);
                });
    }

    // T7: the configured per-tenant quota really reaches the counter, shown by behavior and not by startup alone.
    @Test
    void theConfiguredTenantQuotaReachesTheCounter() {
        runner.withPropertyValues("trustguard.velocity.max-keys-per-tenant=" + TENANT_QUOTA)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    VelocityCounter counter = context.getBean(VelocityCounter.class);
                    MeterRegistry registry = context.getBean(MeterRegistry.class);

                    int lastAdmitted = 0;
                    for (int actor = 1; actor <= TENANT_QUOTA; actor++) {
                        lastAdmitted = counter.increment(TENANT, "actor-" + actor, EVENT, WINDOW);
                    }
                    int refused = counter.increment(TENANT, "actor-" + (TENANT_QUOTA + 1), EVENT, WINDOW);

                    assertThat(lastAdmitted).isEqualTo(1);
                    assertThat(refused).isZero();
                    assertThat(registry.get(InMemoryVelocityCounter.COUNTER_UNTRACKED)
                            .tag(InMemoryVelocityCounter.TAG_REASON, InMemoryVelocityCounter.REASON_TENANT)
                            .counter()
                            .count()).isEqualTo(1.0);
                });
    }
}