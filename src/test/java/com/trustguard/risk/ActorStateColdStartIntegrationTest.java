package com.trustguard.risk;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.trustguard.risk.config.ActorStateRebuildConfig;
import com.trustguard.risk.config.ActorStateRedisConfig;
import com.trustguard.risk.domain.ActorState;
import com.trustguard.risk.domain.ColdStartResult;
import com.trustguard.risk.domain.ColdStartResult.Degraded;
import com.trustguard.risk.domain.ColdStartResult.DegradedReason;
import com.trustguard.risk.domain.ColdStartResult.Found;
import com.trustguard.risk.domain.ColdStartResult.NoHistory;
import com.trustguard.risk.domain.ColdStartResult.Rebuilt;
import com.trustguard.risk.repository.ActorStateKeys;
import com.trustguard.risk.repository.RedisActorStateRepository;
import com.trustguard.risk.service.ActorStateColdStartService;
import com.trustguard.risk.service.ActorStateRebuildService;
import com.trustguard.shared.domain.ActorId;
import com.trustguard.tenant.context.TenantContextHolder;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.retry.Retry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * B-013b AC 1 to 8 against real Redis and real PostgreSQL. The service under test is built by hand so the PostgreSQL
 * read can be counted: a Mockito wrapper that delegates to the real, proxied rebuild service (Ruling 8 of round 1).
 * One test autowires the service bean that Spring creates, to prove the wiring (A3). The test thread never puts a
 * tenant context in the holder: the TenantContext PARAMETER must be enough (Ruling 193). The read takes a primitive
 * long, so every stub and verify of it uses anyLong() (A5).
 */
class ActorStateColdStartIntegrationTest extends RiskIntegrationTestBase {

    private static final Duration TTL = Duration.ofMinutes(10);
    private static final Duration BUDGET = Duration.ofSeconds(5);
    private static final Duration FALLBACK_BUDGET = Duration.ofSeconds(2);
    private static final long FALLBACK_MARGIN_MILLIS = 3_000;
    private static final long WAIT_MILLIS = 10_000;
    private static final long POLL_MILLIS = 25;
    private static final int CALLERS = 16;
    private static final long PG_VERSION = 7;

    @Autowired
    private RedisActorStateRepository redis;
    @Autowired
    private ActorStateRebuildService rebuildProxy;
    @Autowired
    private StringRedisTemplate template;
    @Autowired
    @Qualifier(ActorStateRebuildConfig.EXECUTOR_BEAN_NAME)
    private AsyncTaskExecutor executor;
    @Autowired
    @Qualifier(ActorStateRebuildConfig.RETRY_BEAN_NAME)
    private Retry retry;
    @Autowired
    private ActorStateColdStartService wired;

    private ActorStateRebuildService counting;
    private SimpleMeterRegistry meters;
    private ActorStateColdStartService service;
    private final ActorId actor = new ActorId("actor-" + UUID.randomUUID());

    @BeforeEach
    void setUp() {
        counting = Mockito.mock(ActorStateRebuildService.class, AdditionalAnswers.delegatesTo(rebuildProxy));
        meters = new SimpleMeterRegistry();
        service = new ActorStateColdStartService(redis, counting, executor, retry, meters);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private static void eventually(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > end) {
                fail("The condition did not become true in time.");
            }
            TimeUnit.MILLISECONDS.sleep(POLL_MILLIS);
        }
    }

    private boolean lockExists(Seeded owner) {
        return Boolean.TRUE.equals(template.hasKey(ActorStateKeys.lock(owner.tenantId(), actor)));
    }

    private boolean stateExists(Seeded owner) {
        return Boolean.TRUE.equals(template.hasKey(ActorStateKeys.signals(owner.tenantId(), actor)));
    }

    private ActorStateColdStartService serviceOver(StringRedisTemplate redisTemplate, CircuitBreaker breaker) {
        return new ActorStateColdStartService(new RedisActorStateRepository(redisTemplate, breaker), counting,
                executor, retry, meters);
    }

    @Test
    void a_redis_hit_returns_found_without_any_postgresql_access() {
        Seeded owner = seed();
        ActorState state = ActorStateSamples.sample(0);
        redis.compareAndSet(owner.tenantId(), actor, state, -1, TTL);

        ColdStartResult result = service.load(contextOf(owner), actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Found(state));
        verify(counting, never()).read(any(), any(), anyLong());
        assertThat(lockExists(owner)).isFalse();
    }

    @Test
    void a_miss_with_a_row_is_rebuilt_restored_with_its_version_and_the_lock_is_gone() {
        Seeded owner = seed();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        insertRow(owner.tenantId(), actor, state);

        ColdStartResult result = service.load(contextOf(owner), actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Rebuilt(state));
        assertThat(redis.find(owner.tenantId(), actor, TTL)).contains(state);
        assertThat(lockExists(owner)).isFalse();
        assertThat(meters.counter(ActorStateColdStartService.COUNTER_EXPIRED).count()).isEqualTo(1.0);
    }

    @Test
    void a_miss_without_a_row_is_no_history_and_nothing_is_written_to_redis() {
        Seeded owner = seed();

        ColdStartResult result = service.load(contextOf(owner), actor, TTL, BUDGET);

        assertThat(result).isInstanceOf(NoHistory.class);
        assertThat(stateExists(owner)).isFalse();
        assertThat(lockExists(owner)).isFalse();
    }

    @Test
    void a_caller_waits_while_another_worker_holds_the_lock_and_gets_the_state_it_writes() throws Exception {
        Seeded owner = seed();
        ActorState state = ActorStateSamples.sample(0);
        String foreignToken = redis.tryLock(owner.tenantId(), actor, Duration.ofSeconds(30)).orElseThrow();
        ExecutorService writer = Executors.newSingleThreadExecutor();
        try {
            writer.submit(() -> {
                TimeUnit.MILLISECONDS.sleep(200);
                redis.compareAndSet(owner.tenantId(), actor, state, -1, TTL);
                redis.unlock(owner.tenantId(), actor, foreignToken);
                return null;
            });

            ColdStartResult result = service.load(contextOf(owner), actor, TTL, BUDGET);

            assertThat(result).isEqualTo(new Found(state));
            verify(counting, never()).read(any(), any(), anyLong());
        } finally {
            writer.shutdownNow();
        }
    }

    @Test
    void the_lock_is_released_when_the_postgresql_read_fails() {
        Seeded owner = seed();
        insertRow(owner.tenantId(), actor, ActorStateSamples.sample(PG_VERSION));
        doThrow(new DataAccessResourceFailureException("x")).when(counting).read(any(), any(), anyLong());

        ColdStartResult result = service.load(contextOf(owner), actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.POSTGRES_UNAVAILABLE));
        assertThat(lockExists(owner)).isFalse();
        assertThat(stateExists(owner)).isFalse();
    }

    @Test
    void a_slow_rebuild_returns_degraded_within_the_budget_and_the_state_appears_later() throws Exception {
        Seeded owner = seed();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        insertRow(owner.tenantId(), actor, state);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            release.await(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            long deadline = invocation.getArgument(2);
            return rebuildProxy.read(invocation.getArgument(0), invocation.getArgument(1), deadline);
        }).when(counting).read(any(), any(), anyLong());

        long started = System.nanoTime();
        ColdStartResult result = service.load(contextOf(owner), actor, TTL, Duration.ofMillis(300));
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.REBUILD_TIMEOUT));
        assertThat(elapsedMillis).isLessThan(WAIT_MILLIS / 2);
        assertThat(lockExists(owner)).as("the task still owns the lock").isTrue();
        release.countDown();
        eventually(() -> stateExists(owner) && !lockExists(owner));
        assertThat(redis.find(owner.tenantId(), actor, TTL)).contains(state);
    }

    @Test
    void redis_down_uses_the_postgresql_fallback_without_a_lock_or_a_redis_write() {
        Seeded owner = seed();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        insertRow(owner.tenantId(), actor, state);
        LettuceConnectionFactory unreachable = RiskRedisTestSupport.unreachableFactory();
        try {
            StringRedisTemplate down = new StringRedisTemplate(unreachable);
            down.afterPropertiesSet();

            ColdStartResult result = serviceOver(down, ActorStateRedisConfig.newBreaker())
                    .load(contextOf(owner), actor, TTL, BUDGET);

            assertThat(result).isEqualTo(new Rebuilt(state));
            assertThat(stateExists(owner)).isFalse();
            assertThat(lockExists(owner)).isFalse();
            assertThat(meters.counter(ActorStateColdStartService.COUNTER_UNAVAILABLE).count()).isEqualTo(1.0);
        } finally {
            unreachable.destroy();
        }
    }

    @Test
    void the_fallback_with_an_unreachable_redis_returns_within_the_budget_plus_a_margin() {
        Seeded owner = seed();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        insertRow(owner.tenantId(), actor, state);
        LettuceConnectionFactory unreachable = RiskRedisTestSupport.unreachableFactory();
        try {
            StringRedisTemplate down = new StringRedisTemplate(unreachable);
            down.afterPropertiesSet();
            ActorStateColdStartService fallback = serviceOver(down, ActorStateRedisConfig.newBreaker());

            long started = System.nanoTime();
            ColdStartResult result = fallback.load(contextOf(owner), actor, TTL, FALLBACK_BUDGET);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

            assertThat(result).isEqualTo(new Rebuilt(state));
            assertThat(elapsedMillis).isLessThan(FALLBACK_BUDGET.toMillis() + FALLBACK_MARGIN_MILLIS);
        } finally {
            unreachable.destroy();
        }
    }

    @Test
    void redis_down_with_no_row_is_degraded() {
        Seeded owner = seed();
        LettuceConnectionFactory unreachable = RiskRedisTestSupport.unreachableFactory();
        try {
            StringRedisTemplate down = new StringRedisTemplate(unreachable);
            down.afterPropertiesSet();

            assertThat(serviceOver(down, ActorStateRedisConfig.newBreaker())
                    .load(contextOf(owner), actor, TTL, BUDGET))
                    .isEqualTo(new Degraded(DegradedReason.REDIS_UNAVAILABLE));
        } finally {
            unreachable.destroy();
        }
    }

    @Test
    void an_open_breaker_uses_the_fallback_too() {
        Seeded owner = seed();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        insertRow(owner.tenantId(), actor, state);
        CircuitBreaker open = ActorStateRedisConfig.newBreaker();
        open.transitionToOpenState();

        ColdStartResult result = serviceOver(template, open).load(contextOf(owner), actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Rebuilt(state));
        assertThat(stateExists(owner)).isFalse();
        assertThat(meters.counter(ActorStateColdStartService.COUNTER_UNAVAILABLE).count()).isEqualTo(1.0);
    }

    @Test
    void sixteen_callers_for_one_cold_actor_cause_exactly_one_postgresql_read_and_get_the_same_state()
            throws Exception {
        Seeded owner = seed();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        insertRow(owner.tenantId(), actor, state);
        ExecutorService callers = Executors.newFixedThreadPool(CALLERS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<ColdStartResult>> futures = new ArrayList<>();
            for (int i = 0; i < CALLERS; i++) {
                futures.add(callers.submit(() -> {
                    start.await();
                    return service.load(contextOf(owner), actor, TTL, BUDGET);
                }));
            }
            start.countDown();

            for (Future<ColdStartResult> future : futures) {
                ColdStartResult result = future.get(WAIT_MILLIS, TimeUnit.MILLISECONDS);
                assertThat(result).isIn(new Rebuilt(state), new Found(state));
            }
            verify(counting, times(1)).read(any(), any(), anyLong());
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    void sixteen_callers_for_an_actor_without_a_row_all_get_no_history_and_nothing_is_written()
            throws Exception {
        Seeded owner = seed();
        ExecutorService callers = Executors.newFixedThreadPool(CALLERS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<ColdStartResult>> futures = new ArrayList<>();
            for (int i = 0; i < CALLERS; i++) {
                futures.add(callers.submit(() -> {
                    start.await();
                    return service.load(contextOf(owner), actor, TTL, BUDGET);
                }));
            }
            start.countDown();

            for (Future<ColdStartResult> future : futures) {
                assertThat(future.get(WAIT_MILLIS, TimeUnit.MILLISECONDS)).isInstanceOf(NoHistory.class);
            }
            assertThat(stateExists(owner)).isFalse();
            assertThat(lockExists(owner)).isFalse();
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    void tenant_b_cannot_rebuild_the_actor_of_tenant_a_even_with_the_same_actor_id() {
        Seeded tenantA = seed();
        Seeded tenantB = seed();
        insertRow(tenantA.tenantId(), actor, ActorStateSamples.sample(PG_VERSION));

        ColdStartResult result = service.load(contextOf(tenantB), actor, TTL, BUDGET);

        assertThat(result).isInstanceOf(NoHistory.class);
        assertThat(stateExists(tenantB)).isFalse();
        assertThat(stateExists(tenantA)).isFalse();
    }

    @Test
    void the_background_thread_sees_the_row_and_keeps_no_tenant_context_afterwards() throws Exception {
        Seeded owner = seed();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        insertRow(owner.tenantId(), actor, state);
        ThreadPoolTaskExecutor single = new ThreadPoolTaskExecutor();
        single.setCorePoolSize(1);
        single.setMaxPoolSize(1);
        single.setQueueCapacity(4);
        single.setWaitForTasksToCompleteOnShutdown(false);
        single.initialize();
        try {
            ActorStateColdStartService onSingle = new ActorStateColdStartService(redis, counting, single, retry,
                    meters);

            ColdStartResult result = onSingle.load(contextOf(owner), actor, TTL, BUDGET);
            Future<Boolean> clean = single.submit(() -> TenantContextHolder.get() == null);

            assertThat(result).isEqualTo(new Rebuilt(state));
            assertThat(clean.get(WAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
        } finally {
            single.shutdown();
        }
    }

    @Test
    void a_damaged_row_is_degraded_as_state_invalid_and_the_lock_is_released() {
        Seeded owner = seed();
        insertRowWithFlags(owner.tenantId(), actor, ActorStateSamples.sample(0), "{a,NULL}");

        ColdStartResult result = service.load(contextOf(owner), actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.STATE_INVALID));
        assertThat(lockExists(owner)).isFalse();
        assertThat(stateExists(owner)).isFalse();
        assertThat(meters.counter(ActorStateColdStartService.COUNTER_INVALID).count()).isEqualTo(1.0);
    }

    @Test
    void the_service_bean_that_spring_creates_rebuilds_on_a_miss_and_serves_the_next_call_from_redis() {
        Seeded owner = seed();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        insertRow(owner.tenantId(), actor, state);

        ColdStartResult first = wired.load(contextOf(owner), actor, TTL, BUDGET);
        ColdStartResult second = wired.load(contextOf(owner), actor, TTL, BUDGET);

        assertThat(first).isEqualTo(new Rebuilt(state));
        assertThat(second).isEqualTo(new Found(state));
        assertThat(lockExists(owner)).isFalse();
    }
}