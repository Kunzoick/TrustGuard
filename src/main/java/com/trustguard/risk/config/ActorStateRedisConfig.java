package com.trustguard.risk.config;
import java.time.Duration;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.trustguard.shared.error.ActorStateBuildException;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;

/**
 * The circuit breaker redis-actor-state (Rule 9.6, Ruling 184), created in code with the Rule 9.6 values, so no
 * property key is relied on. The library default of 100 minimum calls would keep a 10-call window closed forever, so
 * minimumNumberOfCalls is set to 10. The breaker ignores IllegalArgumentException and ActorStateBuildException;
 * every other exception raised by a Redis call counts as a failure. The breaker only wraps Redis calls: a miss and
 * a damaged hash are parsed outside it and never count.
 */
@Configuration
public class ActorStateRedisConfig {
    //The breaker name of rule
    public static final String BREAKER_NAME= "redis-actor-state";
    //The bean name of the breaker
    public static final String BREAKER_BEAN_NAME = "redisActorStateCircuitBreaker";
    private static final int WINDOW_SIZE = 10;
    private static final int MINIMUM_CALLS = 10;
    private static final float FAILURE_RATE_PERCENT = 50f;
    private static final Duration WAIT_IN_OPEN_STATE = Duration.ofSeconds(30);
    private static final int HALF_OPEN_CALLS = 3;

    //The breaker bean
    @Bean(name = BREAKER_BEAN_NAME)
    public CircuitBreaker redisActorStateCircuitBreaker() {
        return newBreaker();
    }
    //builds a breaker with the production values
    public static CircuitBreaker newBreaker() {
        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindow(WINDOW_SIZE, MINIMUM_CALLS, CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .failureRateThreshold(FAILURE_RATE_PERCENT)
                .waitDurationInOpenState(WAIT_IN_OPEN_STATE)
                .permittedNumberOfCallsInHalfOpenState(HALF_OPEN_CALLS)
                .ignoreExceptions(IllegalArgumentException.class, ActorStateBuildException.class)
                .build();
        return CircuitBreaker.of(BREAKER_NAME, config);
    }
}
