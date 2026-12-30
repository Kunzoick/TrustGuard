package com.trustguard.risk.repository;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.trustguard.risk.ActorStateSamples;
import com.trustguard.risk.RiskRedisTestSupport;
import com.trustguard.risk.config.ActorStateRedisConfig;
import com.trustguard.risk.domain.ActorState;
import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.domain.TenantId;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-013b Rulings 190 and 195 against a real Redis: the lock (SET NX PX, compare-and-delete release) and
 * restoreIfAbsent. The lock key is read through ActorStateKeys, so no key literal appears here.
 */
class RedisActorStateLockIntegrationTest {

    private static final Duration TTL = Duration.ofMinutes(10);
    private static final Duration LOCK_TTL = Duration.ofSeconds(5);
    private static final long RESTORED_VERSION = 41;

    private LettuceConnectionFactory factory;
    private StringRedisTemplate template;
    private RedisActorStateRepository repository;
    private final TenantId tenant = new TenantId(UUID.randomUUID().toString());
    private final TenantId otherTenant = new TenantId(UUID.randomUUID().toString());
    private final ActorId actor = new ActorId("actor-" + UUID.randomUUID());

    @BeforeEach
    void setUp() {
        factory = RiskRedisTestSupport.connectionFactory();
        template = new StringRedisTemplate(factory);
        template.afterPropertiesSet();
        repository = new RedisActorStateRepository(template, ActorStateRedisConfig.newBreaker());
    }

    @AfterEach
    void tearDown() {
        factory.destroy();
    }

    @Test
    void only_one_of_two_callers_gets_the_lock_and_it_has_a_lifetime() {
        Optional<String> first = repository.tryLock(tenant, actor, LOCK_TTL);
        Optional<String> second = repository.tryLock(tenant, actor, LOCK_TTL);

        assertThat(first).isPresent();
        assertThat(second).isEmpty();
        Long remaining = template.getExpire(ActorStateKeys.lock(tenant, actor), TimeUnit.MILLISECONDS);
        assertThat(remaining).isPositive().isLessThanOrEqualTo(LOCK_TTL.toMillis());
    }

    @Test
    void unlock_with_the_holders_token_deletes_the_lock_and_the_next_caller_gets_it() {
        String token = repository.tryLock(tenant, actor, LOCK_TTL).orElseThrow();

        assertThat(repository.unlock(tenant, actor, token)).isTrue();

        assertThat(repository.tryLock(tenant, actor, LOCK_TTL)).isPresent();
    }

    @Test
    void unlock_with_a_foreign_token_does_not_delete_the_lock() {
        repository.tryLock(tenant, actor, LOCK_TTL).orElseThrow();

        assertThat(repository.unlock(tenant, actor, "not-the-token")).isFalse();

        assertThat(template.hasKey(ActorStateKeys.lock(tenant, actor))).isTrue();
        assertThat(repository.tryLock(tenant, actor, LOCK_TTL)).isEmpty();
    }

    @Test
    void a_lock_that_expired_can_be_taken_and_the_old_holder_cannot_delete_the_new_lock() throws Exception {
        String oldToken = repository.tryLock(tenant, actor, Duration.ofMillis(100)).orElseThrow();
        Thread.sleep(250);

        String newToken = repository.tryLock(tenant, actor, LOCK_TTL).orElseThrow();

        assertThat(repository.unlock(tenant, actor, oldToken)).isFalse();
        assertThat(repository.unlock(tenant, actor, newToken)).isTrue();
    }

    @Test
    void a_lock_is_per_tenant_and_per_actor() {
        repository.tryLock(tenant, actor, LOCK_TTL).orElseThrow();

        assertThat(repository.tryLock(otherTenant, actor, LOCK_TTL)).isPresent();
        assertThat(repository.tryLock(tenant, new ActorId("another-actor"), LOCK_TTL)).isPresent();
    }

    @Test
    void unlock_of_a_lock_that_does_not_exist_returns_false() {
        assertThat(repository.unlock(tenant, actor, "token")).isFalse();
    }

    @Test
    void restore_if_absent_keeps_the_postgresql_version_and_sets_a_lifetime() {
        ActorState restored = ActorStateSamples.sample(RESTORED_VERSION);

        assertThat(repository.restoreIfAbsent(tenant, actor, restored, TTL)).isTrue();

        assertThat(repository.find(tenant, actor, TTL)).contains(restored);
        Long remaining = template.getExpire(ActorStateKeys.signals(tenant, actor), TimeUnit.MILLISECONDS);
        assertThat(remaining).isPositive().isLessThanOrEqualTo(TTL.toMillis());
    }

    @Test
    void restore_if_absent_never_overwrites_an_existing_state() {
        ActorState live = ActorStateSamples.stateA(0);
        assertThat(repository.compareAndSet(tenant, actor, live, -1, TTL)).isTrue();

        assertThat(repository.restoreIfAbsent(tenant, actor, ActorStateSamples.stateB(RESTORED_VERSION), TTL))
                .isFalse();

        assertThat(repository.find(tenant, actor, TTL)).contains(live);
    }

    @Test
    void restore_if_absent_is_per_tenant() {
        repository.restoreIfAbsent(tenant, actor, ActorStateSamples.sample(RESTORED_VERSION), TTL);

        assertThat(repository.find(otherTenant, actor, TTL)).isEmpty();
    }
}
