package com.trustguard.risk.repository;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.trustguard.risk.ActorStateSamples;
import com.trustguard.risk.RiskRedisTestSupport;
import com.trustguard.risk.config.ActorStateRedisConfig;
import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.error.ActorStateBuildException;
import com.trustguard.shared.error.RedisUnavailableException;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** B-013a AC 6 (Rule 9.6, Rulings 184, 186): the production breaker values and its behavior, with Redis mocked. */
@SuppressWarnings({"unchecked", "rawtypes"})
class ActorStateCircuitBreakerTest {

    private static final TenantId TENANT = new TenantId("66666666-6666-4666-8666-666666666666");
    private static final Duration TTL = Duration.ofSeconds(100);
    private static final List<Object> MISS = List.of(Map.of(), -2L);

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final CircuitBreaker breaker = ActorStateRedisConfig.newBreaker();
    private final RedisActorStateRepository repository = new RedisActorStateRepository(redis, breaker);
    private Supplier<List<Object>> behavior = () -> MISS;
    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void stubRedis() {
        when(redis.executePipelined(any(RedisCallback.class))).thenAnswer(invocation -> behavior.get());
    }

    @BeforeEach
    void captureLogs() {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(RedisActorStateRepository.class);
        logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void releaseLogs() {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(RedisActorStateRepository.class))
                .detachAppender(logs);
        logs.stop();
    }

    private void find() {
        repository.find(TENANT, new ActorId("actor-" + UUID.randomUUID()), TTL);
    }

    private void findIgnoringFailure() {
        try {
            find();
        } catch (RedisUnavailableException ex) {
            // expected while the behavior fails
        }
    }

    private void openTheBreaker() {
        AtomicInteger calls = new AtomicInteger();
        behavior = () -> {
            if (calls.incrementAndGet() <= 5) {
                return MISS;
            }
            throw new QueryTimeoutException("SECRET-HOST timed out");
        };
        for (int i = 0; i < 10; i++) {
            findIgnoringFailure();
        }
    }

    @Test
    @DisplayName("the breaker has the Rule 9.6 values: window 10, minimum 10 calls, 50 percent, 30 s, 3 half-open")
    void theProductionValues() {
        CircuitBreakerConfig config = breaker.getCircuitBreakerConfig();

        assertThat(breaker.getName()).isEqualTo("redis-actor-state");
        assertThat(config.getSlidingWindowType()).isEqualTo(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED);
        assertThat(config.getSlidingWindowSize()).isEqualTo(10);
        assertThat(config.getMinimumNumberOfCalls()).isEqualTo(10);
        assertThat(config.getFailureRateThreshold()).isEqualTo(50f);
        assertThat(config.getWaitIntervalFunctionInOpenState().apply(1)).isEqualTo(30_000L);
        assertThat(config.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(3);
    }

    @Test
    @DisplayName("misses are not failures: twenty misses leave the breaker closed with no failed call")
    void missesAreNotFailures() {
        for (int i = 0; i < 20; i++) {
            find();
        }

        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isZero();
    }

    @Test
    @DisplayName("damaged hashes are not failures: twenty damaged reads leave the breaker closed")
    void damagedHashesAreNotFailures() {
        behavior = () -> List.of(Map.of("state_version", "x"), 1000L);

        for (int i = 0; i < 20; i++) {
            assertThatThrownBy(this::find).isInstanceOf(ActorStateBuildException.class);
        }

        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isZero();
    }

    @Test
    @DisplayName("five failures in ten calls open the breaker; before the tenth call it stays closed")
    void opensAfterFiveFailuresInTenCalls() {
        AtomicInteger calls = new AtomicInteger();
        behavior = () -> {
            if (calls.incrementAndGet() <= 5) {
                return MISS;
            }
            throw new QueryTimeoutException("timed out");
        };

        for (int i = 0; i < 9; i++) {
            findIgnoringFailure();
        }
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        findIgnoringFailure();

        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    @DisplayName("an open breaker does not touch Redis and the caller gets RedisUnavailableException")
    void anOpenBreakerDoesNotTouchRedis() {
        openTheBreaker();
        verify(redis, times(10)).executePipelined(any(RedisCallback.class));

        assertThatThrownBy(this::find).isInstanceOf(RedisUnavailableException.class);
        assertThatThrownBy(this::find).isInstanceOf(RedisUnavailableException.class);

        verify(redis, times(10)).executePipelined(any(RedisCallback.class));
    }

    @Test
    @DisplayName("a Redis failure becomes RedisUnavailableException with fixed text and no cause")
    void aFailureHasNoCauseAndNoDetail() {
        behavior = () -> {
            throw new QueryTimeoutException("SECRET-HOST timed out");
        };

        assertThatThrownBy(this::find).isInstanceOf(RedisUnavailableException.class)
                .hasNoCause().hasMessageNotContaining("SECRET");
    }

    @Test
    @DisplayName("after the half-open transition three successful calls close the breaker")
    void halfOpenClosesAfterThreeSuccesses() {
        openTheBreaker();
        behavior = () -> MISS;

        breaker.transitionToHalfOpenState();
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.HALF_OPEN);
        find();
        find();
        find();

        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    @DisplayName("compareAndSet on an unreachable Redis is a failure of the breaker and not of the caller's data")
    void compareAndSetFailsThroughTheBreaker() {
        var down = RiskRedisTestSupport.unreachableFactory();
        try {
            CircuitBreaker own = ActorStateRedisConfig.newBreaker();
            RedisActorStateRepository offline = new RedisActorStateRepository(new StringRedisTemplate(down), own);

            assertThatThrownBy(() -> offline.compareAndSet(TENANT, new ActorId("a"), ActorStateSamples.sample(0), -1,
                    TTL)).isInstanceOf(RedisUnavailableException.class);

            assertThat(own.getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
        } finally {
            down.destroy();
        }
    }

    @Test
    @DisplayName("a failed TTL refresh keeps the read result, counts one failed call, logs a WARN and leaks nothing")
    void aFailedRefreshKeepsTheReadAndLeaksNothing() {
        ActorId actor = new ActorId("actor-" + UUID.randomUUID());
        String key = ActorStateKeys.signals(TENANT, actor);
        behavior = () -> List.of(ActorStateSamples.sample(4).toHash(), 10_000L);
        when(redis.execute(any(RedisCallback.class))).thenThrow(new QueryTimeoutException("SECRET-HOST timed out"));

        var found = repository.find(TENANT, actor, TTL);

        assertThat(found).contains(ActorStateSamples.sample(4));
        assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
        assertThat(breaker.getMetrics().getNumberOfSuccessfulCalls()).isEqualTo(1);
        List<ILoggingEvent> events = List.copyOf(logs.list);
        assertThat(events).anySatisfy(event -> assertThat(event.getLevel()).isEqualTo(Level.WARN));
        for (ILoggingEvent event : events) {
            String text = event.getFormattedMessage() + " " + event.getMessage() + " "
                    + Arrays.toString(event.getArgumentArray());
            assertThat(event.getThrowableProxy()).as("no stack trace in the log").isNull();
            assertThat(text).doesNotContain(key).doesNotContain(TENANT.value()).doesNotContain(actor.value())
                    .doesNotContain("SECRET").doesNotContain("0.8700").doesNotContain("unusual_hour")
                    .doesNotContain("0.7200");
        }
    }
}