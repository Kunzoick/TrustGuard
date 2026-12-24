package com.trustguard.risk.repository;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.trustguard.risk.ActorStateSamples;
import com.trustguard.risk.RiskRedisTestSupport;
import com.trustguard.risk.config.ActorStateRedisConfig;
import com.trustguard.risk.domain.ActorState;
import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.error.ActorStateBuildException;
import com.trustguard.shared.error.RedisUnavailableException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B-013a AC 3 to 6 (Rules 7.10, 8.2 to 8.4, Rulings 182, 183): the repository against a real Redis. */
class RedisActorStateRepositoryIntegrationTest {

    private static final TenantId TENANT = new TenantId("33333333-3333-4333-8333-333333333333");
    private static final TenantId OTHER_TENANT = new TenantId("44444444-4444-4444-8444-444444444444");
    private static final Duration TTL = Duration.ofSeconds(100);
    private static final long TTL_MILLIS = 100_000;
    private static final String SECRET = "SECRET-VALUE";

    private static LettuceConnectionFactory factory;
    private static StringRedisTemplate template;
    private static RedisActorStateRepository repository;

    @BeforeAll
    static void connect() {
        factory = RiskRedisTestSupport.connectionFactory();
        template = new StringRedisTemplate(factory);
        repository = new RedisActorStateRepository(template, ActorStateRedisConfig.newBreaker());
    }

    @AfterAll
    static void disconnect() {
        factory.destroy();
    }

    private static ActorId newActor() {
        return new ActorId("actor-" + UUID.randomUUID());
    }

    private static long remainingMillis(String key) {
        Long remaining = template.getExpire(key, TimeUnit.MILLISECONDS);
        return remaining == null ? -3 : remaining;
    }

    @Test
    @DisplayName("an absent actor is a miss")
    void aMissIsEmpty() {
        assertThat(repository.find(TENANT, newActor(), TTL)).isEmpty();
    }

    @Test
    @DisplayName("create with expected -1, then find returns the same state; the stored key has a TTL")
    void createThenFind() {
        ActorId actor = newActor();
        ActorState state = ActorStateSamples.sample(0);

        assertThat(repository.compareAndSet(TENANT, actor, state, -1, TTL)).isTrue();

        assertThat(repository.find(TENANT, actor, TTL)).contains(state);
        long remaining = remainingMillis(ActorStateKeys.signals(TENANT, actor));
        assertThat(remaining).isBetween(1L, TTL_MILLIS);
    }

    @Test
    @DisplayName("a second create, an update with a wrong version and an update of an absent key all return false")
    void refusedWrites() {
        ActorId actor = newActor();
        assertThat(repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(0), -1, TTL)).isTrue();

        assertThat(repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(0), -1, TTL)).isFalse();
        assertThat(repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(6), 5, TTL)).isFalse();
        assertThat(repository.compareAndSet(TENANT, newActor(), ActorStateSamples.sample(1), 0, TTL)).isFalse();
        assertThat(repository.find(TENANT, actor, TTL).orElseThrow().stateVersion()).isZero();
    }

    @Test
    @DisplayName("an existing hash without a state_version field refuses every write and throws nothing")
    void aHashWithoutAVersionRefusesWrites() {
        ActorId actor = newActor();
        String key = ActorStateKeys.signals(TENANT, actor);
        template.opsForHash().put(key, ActorState.FIELD_BEHAVIORAL_TRUST, "0.5");

        assertThat(repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(6), 5, TTL)).isFalse();
        assertThat(repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(1), 0, TTL)).isFalse();
        assertThat(repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(0), -1, TTL)).isFalse();
        assertThat(template.opsForHash().hasKey(key, ActorState.FIELD_VELOCITY_1S)).isFalse();
    }

    @Test
    @DisplayName("an update with the matching version writes every field and keeps a TTL")
    void anUpdateWrites() {
        ActorId actor = newActor();
        repository.compareAndSet(TENANT, actor, ActorStateSamples.stateA(0), -1, TTL);

        boolean written = repository.compareAndSet(TENANT, actor, ActorStateSamples.stateB(1), 0, TTL);

        assertThat(written).isTrue();
        assertThat(repository.find(TENANT, actor, TTL)).contains(ActorStateSamples.stateB(1));
        assertThat(remainingMillis(ActorStateKeys.signals(TENANT, actor))).isBetween(1L, TTL_MILLIS);
    }

    @Test
    @DisplayName("versions that do not fit are refused in Java before Redis is touched")
    void versionsAreCheckedInJava() {
        ActorId actor = newActor();

        assertThatThrownBy(() -> repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(5), 3, TTL))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(1), -1, TTL))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(0), -2, TTL))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(1), 0,
                Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThat(repository.find(TENANT, actor, TTL)).isEmpty();
    }

    @Test
    @DisplayName("the state of one tenant is invisible to another tenant with the same actor id")
    void tenantsAreIsolated() {
        ActorId actor = newActor();
        repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(0), -1, TTL);

        assertThat(repository.find(OTHER_TENANT, actor, TTL)).isEmpty();
    }

    @Test
    @DisplayName("a damaged hash throws ActorStateBuildException naming the field and never the value")
    void aDamagedHash() {
        ActorId actor = newActor();
        template.opsForHash().putAll(ActorStateKeys.signals(TENANT, actor),
                Map.of("state_version", SECRET, "behavioral_trust", "0.5"));

        assertThatThrownBy(() -> repository.find(TENANT, actor, TTL)).isInstanceOf(ActorStateBuildException.class)
                .hasMessageContaining("state_version").hasMessageNotContaining(SECRET);
    }

    @Test
    @DisplayName("a lifetime above half of the TTL is not touched")
    void aLifetimeAboveHalfIsNotTouched() {
        ActorId actor = newActor();
        String key = ActorStateKeys.signals(TENANT, actor);
        repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(0), -1, TTL);
        template.expire(key, Duration.ofSeconds(80));

        repository.find(TENANT, actor, TTL);

        assertThat(remainingMillis(key)).isBetween(1L, 80_000L);
    }

    @Test
    @DisplayName("a lifetime below half of the TTL is reset to the full TTL")
    void aLifetimeBelowHalfIsReset() {
        ActorId actor = newActor();
        String key = ActorStateKeys.signals(TENANT, actor);
        repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(0), -1, TTL);
        template.expire(key, Duration.ofSeconds(30));

        repository.find(TENANT, actor, TTL);

        assertThat(remainingMillis(key)).isBetween(90_000L, TTL_MILLIS);
    }

    @Test
    @DisplayName("a stored key without any lifetime gets the full TTL on the next read")
    void aKeyWithoutTtlIsFixed() {
        ActorId actor = newActor();
        String key = ActorStateKeys.signals(TENANT, actor);
        repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(0), -1, TTL);
        template.persist(key);
        assertThat(remainingMillis(key)).isEqualTo(-1L);

        Optional<ActorState> found = repository.find(TENANT, actor, TTL);

        assertThat(found).isPresent();
        assertThat(remainingMillis(key)).isBetween(90_000L, TTL_MILLIS);
    }

    @Test
    @DisplayName("with Redis unreachable find and compareAndSet throw RedisUnavailableException")
    void anUnreachableRedis() {
        LettuceConnectionFactory down = RiskRedisTestSupport.unreachableFactory();
        try {
            RedisActorStateRepository offline = new RedisActorStateRepository(new StringRedisTemplate(down),
                    ActorStateRedisConfig.newBreaker());

            assertThatThrownBy(() -> offline.find(TENANT, newActor(), TTL))
                    .isInstanceOf(RedisUnavailableException.class);
            assertThatThrownBy(() -> offline.compareAndSet(TENANT, newActor(), ActorStateSamples.sample(0), -1, TTL))
                    .isInstanceOf(RedisUnavailableException.class);
        } finally {
            down.destroy();
        }
    }
}