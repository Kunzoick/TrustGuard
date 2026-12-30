package com.trustguard.risk.service;

import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import com.trustguard.risk.ActorStateSamples;
import com.trustguard.risk.RiskTestContexts;
import com.trustguard.risk.config.ActorStateRebuildConfig;
import com.trustguard.risk.domain.ActorState;
import com.trustguard.risk.domain.ColdStartResult;
import com.trustguard.risk.domain.ColdStartResult.Degraded;
import com.trustguard.risk.domain.ColdStartResult.DegradedReason;
import com.trustguard.risk.domain.ColdStartResult.Found;
import com.trustguard.risk.domain.ColdStartResult.NoHistory;
import com.trustguard.risk.domain.ColdStartResult.Rebuilt;
import com.trustguard.risk.repository.RedisActorStateRepository;
import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.error.ActorStateBuildException;
import com.trustguard.shared.error.RedisUnavailableException;
import com.trustguard.tenant.context.TenantContext;
import com.trustguard.tenant.context.TenantContextHolder;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * B-013b: the logic of the cold start with a mocked Redis repository and a mocked rebuild service. No Docker. The
 * executor and the retry are the real ones, so the threads, the context hand-over and the retry rules are real. The
 * timing assertions use wide margins; the real bounds are in the Javadoc of the service (a target, not a proof).
 * Real Redis, real PostgreSQL and the proxy are in ActorStateColdStartIntegrationTest. Ruling 209: read takes a
 * primitive long, so every stub and verify of it uses anyLong(). Mockito answers false for an unstubbed
 * restoreIfAbsent, which would enter the conflict path (Ruling 207), so setUp stubs it to true (B2).
 */
class ActorStateColdStartServiceTest {

    private static final Duration TTL = Duration.ofHours(1);
    private static final Duration BUDGET = Duration.ofSeconds(2);
    private static final Duration SHORT_BUDGET = Duration.ofMillis(200);
    private static final Duration TINY_BUDGET = Duration.ofMillis(50);
    private static final long WAIT_MILLIS = 5_000;
    private static final long OVERRUN_MILLIS = 150;
    private static final String ACTOR_VALUE = "actor-secret-77";
    private static final String TOKEN = "token-1";
    private static final String CORRELATION_ID = "correlationId";
    private static final String ADMIN_ID = "adminId";
    private static final long PG_VERSION = 7;

    private final TenantId tenant = new TenantId(UUID.randomUUID().toString());
    private final ActorId actor = new ActorId(ACTOR_VALUE);
    private final TenantContext context = contextOf(tenant);
    private final RedisActorStateRepository redis = mock(RedisActorStateRepository.class);
    private final ActorStateRebuildService rebuild = mock(ActorStateRebuildService.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private ThreadPoolTaskExecutor pool;
    private ActorStateColdStartService service;

    private static TenantContext contextOf(TenantId tenantId) {
        return RiskTestContexts.of(tenantId);
    }

    private static RuntimeException transientFailure() {
        return new CannotGetJdbcConnectionException("x", new SQLTransientConnectionException("pool timeout"));
    }

    @BeforeEach
    void setUp() {
        pool = ActorStateRebuildConfig.newExecutor();
        pool.setWaitForTasksToCompleteOnShutdown(false);
        pool.initialize();
        service = new ActorStateColdStartService(redis, rebuild, pool, ActorStateRebuildConfig.newRetry(), meters);
        logs.start();
        ((Logger) LoggerFactory.getLogger(ActorStateColdStartService.class)).addAppender(logs);
        when(redis.find(any(), any(), any())).thenReturn(Optional.empty());
        when(redis.restoreIfAbsent(any(), any(), any(), any())).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        ((Logger) LoggerFactory.getLogger(ActorStateColdStartService.class)).detachAppender(logs);
        pool.shutdown();
        TenantContextHolder.clear();
        MDC.clear();
    }

    private void holdTheLock() {
        when(redis.tryLock(eq(tenant), eq(actor), any())).thenReturn(Optional.of(TOKEN));
    }

    private void rowExists(ActorState state) {
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenReturn(Optional.of(state));
    }

    private double count(String name) {
        return meters.counter(name).count();
    }

    private double degraded(DegradedReason reason) {
        return meters.counter(ActorStateColdStartService.COUNTER_DEGRADED,
                ActorStateColdStartService.TAG_REASON, reason.name()).count();
    }

    private double lockRelease(String outcome) {
        return meters.counter(ActorStateColdStartService.COUNTER_LOCK_RELEASE,
                ActorStateColdStartService.TAG_OUTCOME, outcome).count();
    }

    private List<ILoggingEvent> logged() {
        return List.copyOf(logs.list);
    }

    private ActorStateColdStartService serviceWith(AsyncTaskExecutor executor, Duration hardBound,
                                                   Duration lockMargin) {
        return new ActorStateColdStartService(redis, rebuild, executor, ActorStateRebuildConfig.newRetry(), meters,
                hardBound, lockMargin);
    }

    /** An executor that hands the work to the real pool and remembers the future of the last task. */
    @SuppressWarnings("unchecked")
    private AsyncTaskExecutor recordingExecutor(AtomicReference<Future<?>> last) {
        AsyncTaskExecutor recording = mock(AsyncTaskExecutor.class);
        when(recording.submit(any(Callable.class))).thenAnswer(invocation -> {
            Future<?> future = pool.submit((Callable<?>) invocation.getArgument(0));
            last.set(future);
            return future;
        });
        return recording;
    }

    private static boolean awaitQuietly(CountDownLatch latch) {
        try {
            return latch.await(WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** An executor of one thread, with its thread busy until the latch is released. */
    private ThreadPoolTaskExecutor busySingleThreadExecutor(int queueCapacity, CountDownLatch release) {
        ThreadPoolTaskExecutor busy = new ThreadPoolTaskExecutor();
        busy.setCorePoolSize(1);
        busy.setMaxPoolSize(1);
        busy.setQueueCapacity(queueCapacity);
        busy.setWaitForTasksToCompleteOnShutdown(false);
        busy.initialize();
        busy.submit(() -> {
            awaitQuietly(release);
            return null;
        });
        return busy;
    }

    // ---------- lock lifetime and arguments ----------

    @Test
    void the_lock_lifetime_is_the_larger_of_budget_and_hard_bound_plus_a_second_capped_at_thirty() {
        assertThat(service.lockTtl(Duration.ofSeconds(2))).isEqualTo(Duration.ofSeconds(5));
        assertThat(service.lockTtl(Duration.ofSeconds(6))).isEqualTo(Duration.ofSeconds(7));
        assertThat(service.lockTtl(Duration.ofMillis(100))).isEqualTo(Duration.ofSeconds(5));
        assertThat(service.lockTtl(Duration.ofSeconds(60))).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    void a_budget_or_ttl_below_one_millisecond_is_rejected() {
        assertThatThrownBy(() -> service.load(context, actor, TTL, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.load(context, actor, Duration.ZERO, BUDGET))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---------- the main paths ----------

    @Test
    void a_redis_hit_returns_found_without_a_lock_or_a_postgresql_read() {
        ActorState state = ActorStateSamples.sample(3);
        when(redis.find(eq(tenant), eq(actor), eq(TTL))).thenReturn(Optional.of(state));

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Found(state));
        verify(redis, never()).tryLock(any(), any(), any());
        verifyNoInteractions(rebuild);
    }

    @Test
    void a_miss_with_a_row_is_rebuilt_with_the_postgresql_version_restored_and_the_lock_released() {
        holdTheLock();
        when(redis.unlock(any(), any(), any())).thenReturn(true);
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        rowExists(state);

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Rebuilt(state));
        verify(redis).restoreIfAbsent(tenant, actor, state, TTL);
        verify(redis).unlock(tenant, actor, TOKEN);
        assertThat(count(ActorStateColdStartService.COUNTER_EXPIRED)).isEqualTo(1.0);
        assertThat(lockRelease("released")).isEqualTo(1.0);
        assertThat(logged()).anyMatch(event -> event.getLevel() == Level.INFO
                && event.getFormattedMessage().equals(ActorStateColdStartService.LOG_EXPIRED));
    }

    @Test
    void a_miss_without_a_row_is_no_history_and_writes_nothing_to_redis() {
        holdTheLock();
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenReturn(Optional.empty());

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isInstanceOf(NoHistory.class);
        verify(redis, never()).restoreIfAbsent(any(), any(), any(), any());
        verify(redis).unlock(tenant, actor, TOKEN);
        assertThat(count(ActorStateColdStartService.COUNTER_EXPIRED)).isZero();
    }

    @Test
    void a_caller_that_does_not_get_the_lock_polls_and_returns_the_state_the_holder_wrote() {
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        when(redis.tryLock(any(), any(), any())).thenReturn(Optional.empty());
        when(redis.find(any(), any(), any())).thenReturn(Optional.empty(), Optional.of(state));

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Found(state));
        verifyNoInteractions(rebuild);
        verify(redis, never()).unlock(any(), any(), any());
    }

    @Test
    void a_state_that_appears_between_the_miss_and_the_lock_is_found_and_the_lock_is_released() {
        holdTheLock();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        when(redis.find(any(), any(), any())).thenReturn(Optional.empty(), Optional.of(state));

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Found(state));
        verify(redis).unlock(tenant, actor, TOKEN);
        verifyNoInteractions(rebuild);
    }

    @Test
    void a_slow_rebuild_returns_degraded_within_the_budget_and_finishes_in_the_background() {
        holdTheLock();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        CountDownLatch release = new CountDownLatch(1);
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenAnswer(invocation -> {
            release.await(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            return Optional.of(state);
        });

        long started = System.nanoTime();
        ColdStartResult result = service.load(context, actor, TTL, SHORT_BUDGET);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.REBUILD_TIMEOUT));
        assertThat(elapsedMillis).isLessThan(WAIT_MILLIS);
        verify(redis, never()).unlock(any(), any(), any());
        release.countDown();
        verify(redis, timeout(WAIT_MILLIS)).restoreIfAbsent(tenant, actor, state, TTL);
        verify(redis, timeout(WAIT_MILLIS)).unlock(tenant, actor, TOKEN);
        assertThat(degraded(DegradedReason.REBUILD_TIMEOUT)).isEqualTo(1.0);
    }

    @Test
    void a_failing_read_is_degraded_and_the_lock_is_still_released() {
        holdTheLock();
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenThrow(new DataAccessResourceFailureException("x"));

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.POSTGRES_UNAVAILABLE));
        verify(redis).unlock(tenant, actor, TOKEN);
        verify(rebuild, times(1)).read(any(), any(), anyLong());
    }

    @Test
    void a_damaged_row_is_degraded_as_state_invalid_with_an_error_log_and_a_counter() {
        holdTheLock();
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenThrow(new ActorStateBuildException("x"));

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.STATE_INVALID));
        assertThat(count(ActorStateColdStartService.COUNTER_INVALID)).isEqualTo(1.0);
        assertThat(logged()).anyMatch(event -> event.getLevel() == Level.ERROR);
        verify(redis).unlock(tenant, actor, TOKEN);
        verify(rebuild, times(1)).read(any(), any(), anyLong());
    }

    @Test
    void a_damaged_hash_in_redis_is_degraded_as_state_invalid() {
        when(redis.find(any(), any(), any())).thenThrow(new ActorStateBuildException("x"));

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.STATE_INVALID));
        verify(redis, never()).tryLock(any(), any(), any());
    }

    // ---------- publication (Rulings 189, 207, 208) ----------

    @Test
    void a_failed_restore_still_returns_the_rebuilt_state() {
        holdTheLock();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        rowExists(state);
        when(redis.restoreIfAbsent(any(), any(), any(), any())).thenThrow(new RedisUnavailableException("x"));

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Rebuilt(state));
        verify(redis).unlock(tenant, actor, TOKEN);
    }

    @Test
    void a_lost_restore_returns_the_winner_that_redis_holds_as_found() {
        holdTheLock();
        ActorState mine = ActorStateSamples.sample(PG_VERSION);
        ActorState winner = ActorStateSamples.stateB(9);
        rowExists(mine);
        when(redis.restoreIfAbsent(any(), any(), any(), any())).thenReturn(false);
        when(redis.find(any(), any(), any())).thenReturn(Optional.empty(), Optional.empty(), Optional.of(winner));

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Found(winner));
        verify(redis).unlock(tenant, actor, TOKEN);
    }

    @Test
    void a_lost_restore_with_a_vanished_key_returns_the_rebuilt_snapshot() {
        holdTheLock();
        ActorState mine = ActorStateSamples.sample(PG_VERSION);
        rowExists(mine);
        when(redis.restoreIfAbsent(any(), any(), any(), any())).thenReturn(false);

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Rebuilt(mine));
    }

    @Test
    void a_lost_restore_with_a_failing_re_read_returns_the_snapshot_and_logs_a_warning() {
        holdTheLock();
        ActorState mine = ActorStateSamples.sample(PG_VERSION);
        rowExists(mine);
        when(redis.restoreIfAbsent(any(), any(), any(), any())).thenReturn(false);
        when(redis.find(any(), any(), any())).thenReturn(Optional.empty(), Optional.empty())
                .thenThrow(new RedisUnavailableException("x"));

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Rebuilt(mine));
        assertThat(logged()).anyMatch(event -> event.getLevel() == Level.WARN);
    }

    @Test
    void a_lost_restore_with_a_corrupt_winner_is_degraded_as_state_invalid_and_never_rebuilt() {
        holdTheLock();
        ActorState mine = ActorStateSamples.sample(PG_VERSION);
        rowExists(mine);
        when(redis.restoreIfAbsent(any(), any(), any(), any())).thenReturn(false);
        when(redis.find(any(), any(), any())).thenReturn(Optional.empty(), Optional.empty())
                .thenThrow(new ActorStateBuildException("x"));

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.STATE_INVALID));
        assertThat(count(ActorStateColdStartService.COUNTER_INVALID)).isEqualTo(1.0);
        assertThat(logged()).anyMatch(event -> event.getLevel() == Level.ERROR);
        verify(redis).unlock(tenant, actor, TOKEN);
    }

    @Test
    void a_task_whose_lock_lease_ended_during_the_read_skips_the_restore_and_still_returns_the_state()
            throws Exception {
        AtomicReference<Future<?>> submitted = new AtomicReference<>();
        ActorStateColdStartService expiring = serviceWith(recordingExecutor(submitted), Duration.ofMillis(10),
                Duration.ZERO);
        holdTheLock();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenAnswer(invocation -> {
            TimeUnit.MILLISECONDS.sleep(250);
            return Optional.of(state);
        });

        ColdStartResult result = expiring.load(context, actor, TTL, Duration.ofMillis(100));

        assertThat(result).isEqualTo(new Degraded(DegradedReason.REBUILD_TIMEOUT));
        assertThat(submitted.get().get(WAIT_MILLIS, TimeUnit.MILLISECONDS)).isEqualTo(new Rebuilt(state));
        verify(redis, never()).restoreIfAbsent(any(), any(), any(), any());
        verify(redis).unlock(tenant, actor, TOKEN);
        assertThat(count(ActorStateColdStartService.COUNTER_RESTORE_SKIPPED)).isEqualTo(1.0);
    }

    // ---------- lock release counters (Ruling 212) ----------

    @Test
    void the_lock_release_counts_not_owner_when_unlock_returns_false_without_a_warning() {
        holdTheLock();
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenReturn(Optional.empty());
        when(redis.unlock(any(), any(), any())).thenReturn(false);

        service.load(context, actor, TTL, BUDGET);

        assertThat(lockRelease("not_owner")).isEqualTo(1.0);
        assertThat(lockRelease("released")).isZero();
        assertThat(lockRelease("failed")).isZero();
        assertThat(logged()).noneMatch(event -> event.getLevel() == Level.WARN);
    }

    @Test
    void the_lock_release_counts_failed_and_warns_when_unlock_throws_and_the_result_is_unchanged() {
        holdTheLock();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        rowExists(state);
        when(redis.unlock(any(), any(), any())).thenThrow(new RedisUnavailableException("x"));

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Rebuilt(state));
        assertThat(lockRelease("failed")).isEqualTo(1.0);
        assertThat(logged()).anyMatch(event -> event.getLevel() == Level.WARN);
    }

    // ---------- Redis unavailable ----------

    @Test
    void redis_down_uses_the_postgresql_fallback_without_a_lock_or_a_redis_write() {
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        when(redis.find(any(), any(), any())).thenThrow(new RedisUnavailableException("x"));
        rowExists(state);

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Rebuilt(state));
        verify(redis, never()).tryLock(any(), any(), any());
        verify(redis, never()).restoreIfAbsent(any(), any(), any(), any());
        assertThat(count(ActorStateColdStartService.COUNTER_UNAVAILABLE)).isEqualTo(1.0);
        assertThat(count(ActorStateColdStartService.COUNTER_EXPIRED)).isZero();
        assertThat(logged()).anyMatch(event -> event.getLevel() == Level.WARN
                && event.getFormattedMessage().equals(ActorStateColdStartService.LOG_UNAVAILABLE));
    }

    @Test
    void redis_down_with_no_row_is_degraded_because_nothing_proves_the_actor_is_new() {
        when(redis.find(any(), any(), any())).thenThrow(new RedisUnavailableException("x"));
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenReturn(Optional.empty());

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.REDIS_UNAVAILABLE));
    }

    @Test
    void a_slow_fallback_is_cancelled_when_the_caller_runs_out_of_budget() {
        when(redis.find(any(), any(), any())).thenThrow(new RedisUnavailableException("x"));
        AtomicReference<Boolean> interrupted = new AtomicReference<>(false);
        CountDownLatch finished = new CountDownLatch(1);
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenAnswer(invocation -> {
            try {
                new CountDownLatch(1).await(WAIT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
            } finally {
                finished.countDown();
            }
            return Optional.empty();
        });

        ColdStartResult result = service.load(context, actor, TTL, SHORT_BUDGET);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.REBUILD_TIMEOUT));
        assertThat(awaitQuietly(finished)).isTrue();
        assertThat(interrupted.get()).isTrue();
    }

    @Test
    void the_fallback_read_deadline_never_exceeds_the_hard_bound_even_with_a_large_budget() {
        when(redis.find(any(), any(), any())).thenThrow(new RedisUnavailableException("x"));
        AtomicLong leftNanos = new AtomicLong();
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenAnswer(invocation -> {
            long deadline = invocation.getArgument(2);
            leftNanos.set(deadline - System.nanoTime());
            return Optional.empty();
        });

        service.load(context, actor, TTL, Duration.ofSeconds(10));

        assertThat(leftNanos.get()).isLessThanOrEqualTo(ActorStateColdStartService.HARD_BOUND.toNanos())
                .isGreaterThan(Duration.ofSeconds(3).toNanos());
    }

    // ---------- the budget on the caller thread (Ruling 206) ----------

    @Test
    void a_slow_first_find_leads_to_no_lock_and_no_further_redis_call_after_the_deadline() {
        when(redis.find(any(), any(), any())).thenAnswer(invocation -> {
            TimeUnit.MILLISECONDS.sleep(OVERRUN_MILLIS);
            return Optional.empty();
        });

        ColdStartResult result = service.load(context, actor, TTL, TINY_BUDGET);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.REBUILD_TIMEOUT));
        verify(redis, times(1)).find(any(), any(), any());
        verify(redis, never()).tryLock(any(), any(), any());
    }

    @Test
    void no_redis_find_follows_a_pause_that_ended_after_the_deadline() {
        when(redis.tryLock(any(), any(), any())).thenAnswer(invocation -> {
            TimeUnit.MILLISECONDS.sleep(OVERRUN_MILLIS);
            return Optional.empty();
        });

        ColdStartResult result = service.load(context, actor, TTL, TINY_BUDGET);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.REBUILD_TIMEOUT));
        verify(redis, times(1)).find(any(), any(), any());
    }

    // ---------- executor and stale tasks ----------

    @Test
    void a_full_executor_gives_degraded_at_once_and_never_runs_the_rebuild_on_the_caller_thread() {
        CountDownLatch release = new CountDownLatch(1);
        ThreadPoolTaskExecutor busy = busySingleThreadExecutor(0, release);
        try {
            ActorStateColdStartService saturated = serviceWith(busy, ActorStateColdStartService.HARD_BOUND,
                    ActorStateColdStartService.LOCK_MARGIN);
            holdTheLock();

            ColdStartResult result = saturated.load(context, actor, TTL, BUDGET);

            assertThat(result).isEqualTo(new Degraded(DegradedReason.EXECUTOR_SATURATED));
            verifyNoInteractions(rebuild);
            verify(redis).unlock(tenant, actor, TOKEN);
        } finally {
            release.countDown();
            busy.shutdown();
        }
    }

    @Test
    void a_task_that_starts_after_its_lock_deadline_does_nothing_and_releases_the_lock() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        ThreadPoolTaskExecutor busy = busySingleThreadExecutor(1, release);
        try {
            ActorStateColdStartService quick = serviceWith(busy, Duration.ofMillis(10), Duration.ZERO);
            holdTheLock();

            ColdStartResult result = quick.load(context, actor, TTL, TINY_BUDGET);
            assertThat(result).isEqualTo(new Degraded(DegradedReason.REBUILD_TIMEOUT));
            TimeUnit.MILLISECONDS.sleep(200);
            release.countDown();

            verify(redis, timeout(WAIT_MILLIS)).unlock(tenant, actor, TOKEN);
            verifyNoInteractions(rebuild);
            assertThat(count(ActorStateColdStartService.COUNTER_REBUILD_SKIPPED)).isEqualTo(1.0);
        } finally {
            release.countDown();
            busy.shutdown();
        }
    }

    // ---------- the retry (Rulings 199, 209, 210; B3) ----------

    @Test
    void a_transient_connection_failure_is_retried_once_when_enough_time_remains() {
        holdTheLock();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenThrow(transientFailure())
                .thenReturn(Optional.of(state));

        ColdStartResult result = service.load(context, actor, TTL, Duration.ofSeconds(5));

        assertThat(result).isEqualTo(new Rebuilt(state));
        verify(rebuild, times(2)).read(any(), any(), anyLong());
    }

    @Test
    void two_failed_attempts_end_as_postgres_unavailable() {
        holdTheLock();
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenThrow(transientFailure());

        ColdStartResult result = service.load(context, actor, TTL, Duration.ofSeconds(5));

        assertThat(result).isEqualTo(new Degraded(DegradedReason.POSTGRES_UNAVAILABLE));
        verify(rebuild, times(2)).read(any(), any(), anyLong());
        verify(redis).unlock(tenant, actor, TOKEN);
    }

    @Test
    void no_second_attempt_is_made_when_less_than_the_connection_timeout_remains() {
        ActorStateColdStartService twoSeconds = serviceWith(pool, Duration.ofSeconds(2), Duration.ofSeconds(1));
        holdTheLock();
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenThrow(transientFailure());

        ColdStartResult result = twoSeconds.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.REBUILD_TIMEOUT));
        verify(rebuild, times(1)).read(any(), any(), anyLong());
    }

    @Test
    void the_second_attempt_is_skipped_when_the_first_attempt_used_up_the_read_deadline() {
        ActorStateColdStartService tight = serviceWith(pool, Duration.ofMillis(50), Duration.ofSeconds(1));
        holdTheLock();
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenAnswer(invocation -> {
            TimeUnit.MILLISECONDS.sleep(OVERRUN_MILLIS);
            throw transientFailure();
        });

        ColdStartResult result = tight.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.REBUILD_TIMEOUT));
        verify(rebuild, times(1)).read(any(), any(), anyLong());
    }

    @Test
    void a_bare_connection_wrapper_is_not_retried() {
        holdTheLock();
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenThrow(new CannotGetJdbcConnectionException("x"));

        ColdStartResult result = service.load(context, actor, TTL, Duration.ofSeconds(5));

        assertThat(result).isEqualTo(new Degraded(DegradedReason.POSTGRES_UNAVAILABLE));
        verify(rebuild, times(1)).read(any(), any(), anyLong());
    }

    @Test
    void a_statement_timeout_is_not_retried_and_is_a_rebuild_timeout() {
        holdTheLock();
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenThrow(new QueryTimeoutException("x"));

        ColdStartResult result = service.load(context, actor, TTL, BUDGET);

        assertThat(result).isEqualTo(new Degraded(DegradedReason.REBUILD_TIMEOUT));
        verify(rebuild, times(1)).read(any(), any(), anyLong());
    }

    // ---------- context hand-over ----------

    @Test
    void the_tenant_of_the_parameter_is_the_only_tenant_that_reaches_keys_and_queries() {
        TenantId other = new TenantId(UUID.randomUUID().toString());
        TenantContextHolder.set(contextOf(other));
        holdTheLock();
        AtomicReference<TenantId> seenInTask = new AtomicReference<>();
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenAnswer(invocation -> {
            seenInTask.set(TenantContextHolder.get().tenantId());
            return Optional.empty();
        });

        service.load(context, actor, TTL, BUDGET);

        assertThat(seenInTask.get()).isEqualTo(tenant);
        verify(redis, never()).find(eq(other), any(), any());
        verify(redis, never()).tryLock(eq(other), any(), any());
        verify(rebuild, never()).read(eq(other), any(), anyLong());
        assertThat(TenantContextHolder.get().tenantId()).isEqualTo(other);
    }

    @Test
    void the_correlation_id_of_the_caller_is_copied_into_the_task() {
        holdTheLock();
        MDC.put(CORRELATION_ID, "corr-1");
        AtomicReference<String> seenInTask = new AtomicReference<>();
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenAnswer(invocation -> {
            seenInTask.set(MDC.get(CORRELATION_ID));
            return Optional.empty();
        });

        service.load(context, actor, TTL, BUDGET);

        assertThat(seenInTask.get()).isEqualTo("corr-1");
    }

    @Test
    void only_the_contract_mdc_keys_reach_the_task() {
        holdTheLock();
        MDC.put(CORRELATION_ID, "corr-1");
        MDC.put(ADMIN_ID, "admin-9");
        AtomicReference<String> correlation = new AtomicReference<>();
        AtomicReference<String> admin = new AtomicReference<>("untouched");
        when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenAnswer(invocation -> {
            correlation.set(MDC.get(CORRELATION_ID));
            admin.set(MDC.get(ADMIN_ID));
            return Optional.empty();
        });

        service.load(context, actor, TTL, BUDGET);

        assertThat(correlation.get()).isEqualTo("corr-1");
        assertThat(admin.get()).isNull();
    }

    @Test
    void the_pool_thread_keeps_no_tenant_context_and_no_mdc_after_a_task() throws Exception {
        ThreadPoolTaskExecutor single = new ThreadPoolTaskExecutor();
        single.setCorePoolSize(1);
        single.setMaxPoolSize(1);
        single.setQueueCapacity(4);
        single.setWaitForTasksToCompleteOnShutdown(false);
        single.initialize();
        try {
            ActorStateColdStartService onSingle = serviceWith(single, ActorStateColdStartService.HARD_BOUND,
                    ActorStateColdStartService.LOCK_MARGIN);
            holdTheLock();
            MDC.put(CORRELATION_ID, "corr-2");
            when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenReturn(Optional.empty());
            onSingle.load(context, actor, TTL, BUDGET);
            when(rebuild.read(eq(tenant), eq(actor), anyLong())).thenThrow(new DataAccessResourceFailureException("x"));
            onSingle.load(context, actor, TTL, BUDGET);

            Future<Boolean> clean = single.submit(
                    () -> TenantContextHolder.get() == null && MDC.get(CORRELATION_ID) == null);

            assertThat(clean.get(WAIT_MILLIS, TimeUnit.MILLISECONDS)).isTrue();
        } finally {
            single.shutdown();
        }
    }

    // ---------- logs ----------

    @Test
    void no_log_text_contains_a_tenant_id_an_actor_id_or_a_state_value() {
        holdTheLock();
        ActorState state = ActorStateSamples.sample(PG_VERSION);
        rowExists(state);
        service.load(context, actor, TTL, BUDGET);
        when(redis.find(any(), any(), any())).thenThrow(new RedisUnavailableException("x"));
        service.load(context, actor, TTL, BUDGET);

        assertThat(logged()).isNotEmpty();
        for (ILoggingEvent event : logged()) {
            String text = event.getFormattedMessage();
            assertThat(text).doesNotContain(tenant.value()).doesNotContain(ACTOR_VALUE)
                    .doesNotContain(state.behavioralTrust().toPlainString());
        }
    }
}