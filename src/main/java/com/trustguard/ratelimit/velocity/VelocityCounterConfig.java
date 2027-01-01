package com.trustguard.ratelimit.velocity;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Chooses the velocity counter by configuration (Ruling 221, Rule 8.7). The bean is declared with the interface type,
 * so a caller can only ever depend on VelocityCounter. The value memory creates the in-memory counter. The value
 * redis, whose counter is V2, stops the application at startup with a fixed message, so an operator who sets it
 * before the Redis counter exists never runs with silent per-instance counters. Any other value is rejected earlier,
 * by VelocityProperties.
 */
@Configuration
@EnableConfigurationProperties(VelocityProperties.class)
public class VelocityCounterConfig {
    // The bean name of the velocity counter.
    public static final String COUNTER_BEAN_NAME = "velocityCounter";
    // The fixed message of the startup failure for the redis backend.
    public static final String MESSAGE_REDIS_UNAVAILABLE =
            "The redis velocity backend is not available in this version. Set trustguard.velocity.backend to memory.";

    //The velocity counter bean
    @Bean(name = COUNTER_BEAN_NAME)
    public VelocityCounter velocityCounter(VelocityProperties properties, MeterRegistry registry) {
        if (!VelocityProperties.BACKEND_MEMORY.equals(properties.backend())) {
            throw new IllegalStateException(MESSAGE_REDIS_UNAVAILABLE);
        }
        return new InMemoryVelocityCounter(properties.maxKeys(), properties.maxKeysPerTenant(), registry);
    }
}

