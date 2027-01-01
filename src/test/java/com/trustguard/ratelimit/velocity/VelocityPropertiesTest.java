package com.trustguard.ratelimit.velocity;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VelocityPropertiesTest {

    private static final int DEFAULT_MAX_KEYS = 50_000;
    private static final int DEFAULT_MAX_KEYS_PER_TENANT = 12_500;
    private static final int MIN_MAX_KEYS = 1_000;
    private static final int MIN_PER_TENANT = 100;
    private static final int UPPER_BOUND = 10_000_000;

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withUserConfiguration(PropertiesOnly.class);

    @Configuration
    @EnableConfigurationProperties(VelocityProperties.class)
    static class PropertiesOnly {
    }

    @Test
    void defaultsApplyWhenNothingIsConfigured() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            VelocityProperties properties = context.getBean(VelocityProperties.class);
            assertThat(properties.backend()).isEqualTo(VelocityProperties.BACKEND_MEMORY);
            assertThat(properties.maxKeys()).isEqualTo(DEFAULT_MAX_KEYS);
            assertThat(properties.maxKeysPerTenant()).isEqualTo(DEFAULT_MAX_KEYS_PER_TENANT);
        });
    }

    @Test
    void explicitValuesAreBound() {
        runner.withPropertyValues(
                        "trustguard.velocity.max-keys=2000",
                        "trustguard.velocity.max-keys-per-tenant=500")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    VelocityProperties properties = context.getBean(VelocityProperties.class);
                    assertThat(properties.maxKeys()).isEqualTo(2_000);
                    assertThat(properties.maxKeysPerTenant()).isEqualTo(500);
                });
    }

    @Test
    void redisIsAcceptedHereAndRejectedByTheConfig() {
        runner.withPropertyValues("trustguard.velocity.backend=redis")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(VelocityProperties.class).backend())
                            .isEqualTo(VelocityProperties.BACKEND_REDIS);
                });
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"foo", "Redis", "MEMORY", "kafka"})
    void invalidBackendIsRejectedWithTheFixedMessage(String backend) {
        assertThatThrownBy(() -> new VelocityProperties(backend, DEFAULT_MAX_KEYS, DEFAULT_MAX_KEYS_PER_TENANT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(VelocityProperties.MESSAGE_BACKEND);
    }

    @Test
    void invalidBackendFailsStartupWhenBoundFromConfiguration() {
        runner.withPropertyValues("trustguard.velocity.backend=foo")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure()
                            .rootCause()
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessage(VelocityProperties.MESSAGE_BACKEND);
                });
    }

    @Test
    void maxKeysBelowTheFloorIsRejectedAndTheFloorIsAccepted() {
        assertThatThrownBy(() -> new VelocityProperties(
                VelocityProperties.BACKEND_MEMORY, MIN_MAX_KEYS - 1, MIN_PER_TENANT))
                .isInstanceOf(IllegalStateException.class);

        VelocityProperties atFloor = new VelocityProperties(
                VelocityProperties.BACKEND_MEMORY, MIN_MAX_KEYS, MIN_PER_TENANT);
        assertThat(atFloor.maxKeys()).isEqualTo(MIN_MAX_KEYS);
    }

    @Test
    void maxKeysAboveTheUpperBoundIsRejectedAndTheBoundIsAccepted() {
        assertThatThrownBy(() -> new VelocityProperties(
                VelocityProperties.BACKEND_MEMORY, UPPER_BOUND + 1, DEFAULT_MAX_KEYS_PER_TENANT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("trustguard.velocity.max-keys must be between 1000 and 10000000.");

        VelocityProperties atBound = new VelocityProperties(
                VelocityProperties.BACKEND_MEMORY, UPPER_BOUND, DEFAULT_MAX_KEYS_PER_TENANT);
        assertThat(atBound.maxKeys()).isEqualTo(UPPER_BOUND);
    }

    @Test
    void maxKeysAboveTheUpperBoundFailsStartupWhenBoundFromConfiguration() {
        runner.withPropertyValues("trustguard.velocity.max-keys=10000001")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context).getFailure()
                            .rootCause()
                            .isInstanceOf(IllegalStateException.class);
                });
    }

    @Test
    void perTenantBelowTheFloorIsRejected() {
        assertThatThrownBy(() -> new VelocityProperties(
                VelocityProperties.BACKEND_MEMORY, DEFAULT_MAX_KEYS, MIN_PER_TENANT - 1))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void perTenantAboveMaxKeysIsRejectedAndEqualIsAccepted() {
        assertThatThrownBy(() -> new VelocityProperties(
                VelocityProperties.BACKEND_MEMORY, MIN_MAX_KEYS, MIN_MAX_KEYS + 1))
                .isInstanceOf(IllegalStateException.class);

        VelocityProperties equal = new VelocityProperties(
                VelocityProperties.BACKEND_MEMORY, MIN_MAX_KEYS, MIN_MAX_KEYS);
        assertThat(equal.maxKeysPerTenant()).isEqualTo(MIN_MAX_KEYS);
    }
}