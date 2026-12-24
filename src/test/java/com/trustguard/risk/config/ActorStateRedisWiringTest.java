package com.trustguard.risk.config;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.trustguard.risk.repository.RedisActorStateRepository;
import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.error.RedisUnavailableException;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** B-013a (Ruling 184): the configuration and the repository wire in a Spring context, by qualifier. */
@SuppressWarnings({"unchecked", "rawtypes"})
class ActorStateRedisWiringTest {

    private static final TenantId TENANT = new TenantId("77777777-7777-4777-8777-777777777777");
    private static final Duration TTL = Duration.ofSeconds(100);

    private static StringRedisTemplate failingRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.executePipelined(any(RedisCallback.class))).thenThrow(new QueryTimeoutException("timed out"));
        return redis;
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(ActorStateRedisConfig.class, RedisActorStateRepository.class)
            .withBean(StringRedisTemplate.class, ActorStateRedisWiringTest::failingRedis);

    @Test
    @DisplayName("the config and the repository wire; the breaker bean has the bean name and the breaker name")
    void theBeansWire() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(RedisActorStateRepository.class);
            assertThat(context).hasBean("redisActorStateCircuitBreaker");
            CircuitBreaker breaker = context.getBean("redisActorStateCircuitBreaker", CircuitBreaker.class);
            assertThat(breaker.getName()).isEqualTo("redis-actor-state");
        });
    }

    @Test
    @DisplayName("with a second, primary CircuitBreaker bean the repository still uses redis-actor-state")
    void theQualifierWinsOverAPrimaryBreaker() {
        runner.withBean("otherBreaker", CircuitBreaker.class, () -> CircuitBreaker.ofDefaults("other"),
                definition -> definition.setPrimary(true)).run(context -> {
            assertThat(context).hasNotFailed();
            RedisActorStateRepository repository = context.getBean(RedisActorStateRepository.class);
            CircuitBreaker own = context.getBean("redisActorStateCircuitBreaker", CircuitBreaker.class);
            CircuitBreaker other = context.getBean("otherBreaker", CircuitBreaker.class);

            assertThatThrownBy(() -> repository.find(TENANT, new ActorId("actor-1"), TTL))
                    .isInstanceOf(RedisUnavailableException.class);

            assertThat(own.getMetrics().getNumberOfFailedCalls()).isEqualTo(1);
            assertThat(other.getMetrics().getNumberOfFailedCalls()).isZero();
        });
    }
}