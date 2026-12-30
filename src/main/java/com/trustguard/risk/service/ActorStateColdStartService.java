package com.trustguard.risk.service;
import java.time.Duration;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.stereotype.Service;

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
import com.trustguard.shared.error.ScoringTimeoutException;
import com.trustguard.tenant.context.TenantContext;
import com.trustguard.tenant.context.TenantContextHolder;

import io.github.resilience4j.retry.Retry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The cold start of an actor (Rule 8.5, Rulings 188 to 212): returns the actor state from Redis, or rebuilds it from
 * PostgreSQL, or says that it could not, within a time budget.
 *
 * <p>Flow. A Redis hit returns Found at once, with no lock and no PostgreSQL access. On a miss the caller loops:
 * take the lock (SET NX PX, random token), or poll Redis with a 10 ms wait that doubles to 40 ms (plus or minus 25%
 * jitter) until another worker's state appears (Found, decision D6) or the budget ends. The holder re-reads Redis
 * once (the state may have appeared between the miss and the lock) and then hands the rebuild to the executor. A
 * state with no row in PostgreSQL is NoHistory and nothing is written to Redis. A restored state keeps its
 * PostgreSQL version (Ruling 195). A failed Redis write after a rebuild is logged and the state is still returned
 * (Ruling 189).
 *
 * <p>TIMING MODEL (Ruling 206, wording of B4). The caller budget B is a parameter. Redis commands time out after
 * 50 ms and the connect after 200 ms (Rule 9.8); a pooled connection wait is at most 3 s (Rule 8.8, CONNECTION_TIMEOUT);
 * the hard bound is 4 s; the lock TTL is max(B, 4 s) + 1 s, at most 30 s; the read deadline is
 * start + min(4 s, lockDeadline - start). The Redis calls on the caller thread are bounded by the Lettuce timeouts,
 * NOT by B: the budget is rechecked before every Redis call that follows a pause, so a spent budget ends the loop
 * without another call. load() returns within B + at most two Redis command timeouts + scheduling, and it never
 * waits on PostgreSQL beyond B. This is a TARGET bound shown by tests, not a proof.
 *
 * <p>What bounds each step of the background worker (B4). The 4 s hard bound is the PostgreSQL READ deadline, not the
 * total worker lifetime. Queue wait: the stale-task guard (a task that starts after its lock deadline does nothing).
 * The read: the deadline, which becomes the statement timeout inside the transaction (Ruling 209). A second attempt
 * runs only if at least CONNECTION_TIMEOUT remains. Restore, re-read and unlock: the Redis command timeout. The
 * lease itself: the lock TTL.
 *
 * <p>Ownership of the lock (Rulings 190, 191; ADR-011 pending). Once the rebuild task is submitted it owns the
 * lock and releases it when it ends. A caller that runs out of budget returns Degraded(REBUILD_TIMEOUT) and does NOT
 * cancel the task and does NOT release the lock: the rebuild finishes in the background and writes Redis, so the
 * next request finds the state.
 *
 * <p>Publication invariant (Ruling 208, wording of B4): lease-checked, non-overwriting publication. This is NOT
 * fencing. restoreIfAbsent is idempotent and never overwrites an existing hash. Before it, the task checks its lock
 * deadline; if the lease has expired it skips the restore, counts it (risk.actor_state.restore_skipped) and still
 * returns the state it read. The window between the lease check and the Redis call remains; it is bounded by one
 * Redis command timeout and is harmless because the write never overwrites. When the restore reports that a hash
 * already exists (Ruling 207), Redis is read again: a valid winner is returned as Found, a vanished key or a failing
 * re-read returns Rebuilt, a corrupt winner is Degraded(STATE_INVALID) with no repair (decision D5).
 *
 * <p>Redis failure (Rule 9.8, Ruling 189). A RedisUnavailableException or an open breaker switches to the PostgreSQL
 * fallback: no lock and no Redis write, the read runs on the executor with readDeadline =
 * min(caller deadline, task start + hard bound), and a caller timeout cancels the task. Redis down plus a state that
 * exists is Rebuilt. Redis down plus no row is Degraded(REDIS_UNAVAILABLE), because nothing proves that the actor is
 * new while Redis cannot be asked (debt F8: no negative cache and no postgres-scoring breaker yet).
 *
 * <p>Threads. The PostgreSQL read runs on actorRebuildExecutor (Ruling 192, a third pool: Rule 3.2 deviation, ADR-011
 * pending); a rejected task is Degraded(EXECUTOR_SATURATED) and never runs on the caller thread. The TenantContext
 * PARAMETER is the only source of the tenant (Ruling 193): the caller thread never reads the holder, the task sets
 * the holder from the parameter and clears it in finally. Only the Contract MDC keys correlationId, tenantId,
 * environment and service are copied into the task and cleared in finally (Ruling 211; Rules 14.1, 14.2, 17.8).
 * Failures in the task are logged by class name, counted, and never silent (Rule 17.10). The PostgreSQL read is
 * retried once for a transient connection failure only (Rulings 199 and 210, Rule 9.7).
 *
 * <p>Logs and counters (Rulings 196 and 212). Each log text is fixed. No tenant id, actor id or state value is ever
 * logged. The log actor_state_expired is INFO; a WARN per call would flood the log during a mass cold start, so the
 * counter carries the volume. The lock release counts under risk.actor_state.lock_release with the bounded tag
 * outcome = released, not_owner or failed; unlock returning false is not_owner and is not a WARN. The audit event
 * of Rule 7.10 belongs to the scoring batch; here it is a log and a counter.
 */
@Service
public class ActorStateColdStartService {
    private static final Logger log = LoggerFactory.getLogger(ActorStateColdStartService.class);

    //The fixed log text of a state that was missing in Redis but present in PostgreSQL
    public static final String LOG_EXPIRED = "actor_state_expired";
    //The fixed log text of a load while Redis was unavailable
    public static final String LOG_UNAVAILABLE = "actor_state_unavailable";
    //The counter of states rebuilt after a Redis miss
    public static final String COUNTER_EXPIRED = "risk.actor_state.expired";
    //The counter of loads that used the PostgreSQL fallback
    public static final String COUNTER_UNAVAILABLE = "risk.actor_state.unavailable";
    //The counter of damaged hashes or rows
    public static final String COUNTER_INVALID = "risk.actor_state.invalid";
    //The counter of rebuild tasks that started too late and did nothing
    public static final String COUNTER_REBUILD_SKIPPED = "risk.actor_state.rebuild_skipped";
    //The counter of restores that were skipped because the lock lease had expired (Ruling 208)
    public static final String COUNTER_RESTORE_SKIPPED = "risk.actor_state.restore_skipped";
    //The counter of tasks that ended with an unexpected failure
    public static final String COUNTER_TASK_FAILED = "risk.actor_state.task_failed";
    //The counter of degraded results, tagged with the reason
    public static final String COUNTER_DEGRADED = "risk.actor_state.degraded";
    //The tag of the degraded counter
    public static final String TAG_REASON = "reason";
    //The counter of lock releases, tagged with the outcome (Ruling 212)
    public static final String COUNTER_LOCK_RELEASE = "risk.actor_state.lock_release";
    //The tag of the lock release counter
    public static final String TAG_OUTCOME = "outcome";
    //The longest a background read may run (Ruling 190)
    public static final Duration HARD_BOUND = Duration.ofSeconds(4);
    //The time added to the budget and to the hard bound in the lock lifetime
    public static final Duration LOCK_MARGIN = Duration.ofSeconds(1);
    //The longest lock lifetime (Ruling 190)
    public static final Duration MAX_LOCK_TTL = Duration.ofSeconds(30);
    //The Hikari connection timeout (Rule 8.8). A second attempt needs at least this much time left (Ruling 209).
    public static final Duration CONNECTION_TIMEOUT = Duration.ofSeconds(3);

    private static final List<String> MDC_KEYS = List.of("correlationId", "tenantId", "environment", "service");
    private static final long POLL_MIN_NANOS = TimeUnit.MILLISECONDS.toNanos(10);
    private static final long POLL_MAX_NANOS = TimeUnit.MILLISECONDS.toNanos(40);
    private static final int POLL_GROWTH = 2;
    private static final int JITTER_DIVISOR = 4;
    private static final String MESSAGE_SKIPPED = "Actor state rebuild task started after its lock deadline.";
    private static final String MESSAGE_RESTORE_SKIPPED = "Actor state restore was skipped, the lock lease expired.";
    private static final String MESSAGE_INVALID = "Actor state is damaged and was not used.";
    private static final String MESSAGE_RESTORE_FAILED = "Actor state restore into Redis failed. exception={}";
    private static final String MESSAGE_REREAD_FAILED = "Actor state re-read after a restore conflict failed. "
            + "exception={}";
    private static final String MESSAGE_UNLOCK_FAILED = "Actor state lock release failed. exception={}";
    private static final String MESSAGE_POSTGRES_FAILED = "Actor state PostgreSQL read failed. exception={}";
    private static final String MESSAGE_TASK_FAILED = "Actor state background task failed. exception={}";
    private static final String MESSAGE_RETRY_SKIPPED = "Less than the connection timeout is left for a retry.";
    private static final String MESSAGE_BUDGET = "budget must be at least one millisecond.";
    private static final String MESSAGE_TTL = "ttl must be at least one millisecond.";
    private static final ColdStartResult NO_HISTORY = new NoHistory();

    //The outcomes of a lock release. The tag values are a bounded set
    private enum LockRelease{
        RELEASED("released"), NOT_OWNER("not_owner"), FAILED("failed");
        private final String tag;

        LockRelease(String tag){
            this.tag= tag;
        }
    }
    private final RedisActorStateRepository redis;
    private final ActorStateRebuildService rebuild;
    private final AsyncTaskExecutor executor;
    private final Retry retry;
    private final Duration hardBound;
    private final Duration lockMargin;
    private final Counter expiredCounter;
    private final Counter unavailableCounter;
    private final Counter invalidCounter;
    private final Counter skippedCounter;
    private final Counter restoreSkippedCounter;
    private final Counter taskFailedCounter;
    private final Map<DegradedReason, Counter> degradedCounters = new EnumMap<>(DegradedReason.class);
    private final Map<LockRelease, Counter> lockReleaseCounters = new EnumMap<>(LockRelease.class);

    //Creates the service with the production bounds
    @Autowired
    public ActorStateColdStartService(RedisActorStateRepository redis, ActorStateRebuildService rebuild,
                                      @Qualifier(ActorStateRebuildConfig.EXECUTOR_BEAN_NAME) AsyncTaskExecutor executor,
                                      @Qualifier(ActorStateRebuildConfig.RETRY_BEAN_NAME) Retry retry,
                                      MeterRegistry meterRegistry){
        this(redis, rebuild, executor, retry, meterRegistry, HARD_BOUND, LOCK_MARGIN);
    }
    //Creates the service with other bounds, For tests, so that the stale-task guard can be reached in milliseconds
    ActorStateColdStartService(RedisActorStateRepository redis, ActorStateRebuildService rebuild,
                               AsyncTaskExecutor executor, Retry retry, MeterRegistry meterRegistry,
                               Duration hardBound, Duration lockMargin) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.rebuild = Objects.requireNonNull(rebuild, "rebuild");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.retry = Objects.requireNonNull(retry, "retry");
        this.hardBound = Objects.requireNonNull(hardBound, "hardBound");
        this.lockMargin = Objects.requireNonNull(lockMargin, "lockMargin");
        Objects.requireNonNull(meterRegistry, "meterRegistry");
        this.expiredCounter = meterRegistry.counter(COUNTER_EXPIRED);
        this.unavailableCounter = meterRegistry.counter(COUNTER_UNAVAILABLE);
        this.invalidCounter = meterRegistry.counter(COUNTER_INVALID);
        this.skippedCounter = meterRegistry.counter(COUNTER_REBUILD_SKIPPED);
        this.restoreSkippedCounter = meterRegistry.counter(COUNTER_RESTORE_SKIPPED);
        this.taskFailedCounter = meterRegistry.counter(COUNTER_TASK_FAILED);
        for (DegradedReason reason : DegradedReason.values()) {
            degradedCounters.put(reason, meterRegistry.counter(COUNTER_DEGRADED, TAG_REASON, reason.name()));
        }
        for (LockRelease outcome : LockRelease.values()) {
            lockReleaseCounters.put(outcome, meterRegistry.counter(COUNTER_LOCK_RELEASE, TAG_OUTCOME, outcome.tag));
        }
    }
    //The lock lifetime for a budget: max(budget, hardBound) + margin, at most 30 seconds
    // (Ruling 190, unchanged by 213).
    Duration lockTtl(Duration budget){
        Duration wanted= budget.compareTo(hardBound) > 0 ? budget : hardBound;
        Duration withMargin= wanted.plus(lockMargin);
        return withMargin.compareTo(MAX_LOCK_TTL) > 0 ? MAX_LOCK_TTL : withMargin;
    }
    //loads the state of an actor
    public ColdStartResult load(TenantContext context, ActorId actorId, Duration ttl, Duration budget) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(ttl, "ttl");
        Objects.requireNonNull(budget, "budget");
        if (ttl.toMillis() < 1) {
            throw new IllegalArgumentException(MESSAGE_TTL);
        }
        if (budget.toMillis() < 1) {
            throw new IllegalArgumentException(MESSAGE_BUDGET);
        }
        long deadline = System.nanoTime() + budget.toNanos();
        ColdStartResult result = loadWithin(context, actorId, ttl, budget, deadline);
        if (result instanceof Degraded degraded) {
            degradedCounters.get(degraded.reason()).increment();
        }
        return result;
    }
    private ColdStartResult loadWithin(TenantContext context, ActorId actorId, Duration ttl, Duration budget,
                                       long deadline) {
        try {
            Optional<ActorState> hit = redis.find(context.tenantId(), actorId, ttl);
            if (hit.isPresent()) {
                return new Found(hit.get());
            }
            return coldStart(context, actorId, ttl, budget, deadline);
        } catch (RedisUnavailableException ex) {
            return fallback(context, actorId, deadline);
        } catch (ActorStateBuildException ex) {
            return invalidState();
        }
    }
    //The acquire-or-poll loop. The budget is rechecked before every Redis call
    private ColdStartResult coldStart(TenantContext context, ActorId actorId, Duration ttl, Duration budget,
                                      long deadline) {
        TenantId tenant = context.tenantId();
        Duration lockTtl = lockTtl(budget);
        long wait = POLL_MIN_NANOS;
        while (true) {
            if (remaining(deadline) <= 0) {
                return new Degraded(DegradedReason.REBUILD_TIMEOUT);
            }
            long issuedAt = System.nanoTime();
            Optional<String> token = redis.tryLock(tenant, actorId, lockTtl);
            if (token.isPresent()) {
                return rebuildAsHolder(context, actorId, ttl, deadline, token.get(), issuedAt + lockTtl.toNanos());
            }
            if (!pause(Math.min(jittered(wait), Math.max(remaining(deadline), 0)))) {
                return new Degraded(DegradedReason.INTERRUPTED);
            }
            wait = Math.min(wait * POLL_GROWTH, POLL_MAX_NANOS);
            if (remaining(deadline) <= 0) {
                return new Degraded(DegradedReason.REBUILD_TIMEOUT);
            }
            Optional<ActorState> appeared = redis.find(tenant, actorId, ttl);
            if (appeared.isPresent()) {
                return new Found(appeared.get());
            }
        }
    }
    private ColdStartResult rebuildAsHolder(TenantContext context, ActorId actorId, Duration ttl, long deadline,
                                            String token, long lockDeadline) {
        TenantId tenant = context.tenantId();
        boolean submitted = false;
        try {
            if (remaining(deadline) <= 0) {
                return new Degraded(DegradedReason.REBUILD_TIMEOUT);
            }
            Optional<ActorState> again = redis.find(tenant, actorId, ttl);
            if (again.isPresent()) {
                return new Found(again.get());
            }
            Future<ColdStartResult> future;
            try {
                future = executor.submit(inContext(context, contractMdc(),
                        () -> holderTask(context, actorId, ttl, token, lockDeadline)));
            } catch (RejectedExecutionException ex) {
                return new Degraded(DegradedReason.EXECUTOR_SATURATED);
            }
            submitted = true;
            return await(future, deadline, false);
        } finally {
            if (!submitted) {
                unlockQuietly(tenant, actorId, token);
            }
        }
    }
    //Runs on the pool thread. Owns the lock from the moment it was submitted and always release it.
    private ColdStartResult holderTask(TenantContext context, ActorId actorId, Duration ttl, String token,
                                       long lockDeadline) {
        TenantId tenant = context.tenantId();
        try {
            long start = System.nanoTime();
            if (start - lockDeadline >= 0) {
                skippedCounter.increment();
                log.warn(MESSAGE_SKIPPED);
                return new Degraded(DegradedReason.REBUILD_TIMEOUT);
            }
            long readDeadline = start + Math.min(hardBound.toNanos(), lockDeadline - start);
            ColdStartResult result = readPostgres(context, actorId, readDeadline);
            if (result instanceof Rebuilt rebuilt) {
                expiredCounter.increment();
                log.info(LOG_EXPIRED);
                return publish(tenant, actorId, rebuilt.state(), ttl, lockDeadline);
            }
            return result;
        } finally {
            unlockQuietly(tenant, actorId, token);
        }
    }
    //Lease-checked, non-overwriting publication. Returns what the waiting caller should get,
    //the state that was read, unless redis already holds a winner
    private ColdStartResult publish(TenantId tenant, ActorId actorId, ActorState state, Duration ttl,
                                    long lockDeadline) {
        if (System.nanoTime() - lockDeadline >= 0) {
            restoreSkippedCounter.increment();
            log.warn(MESSAGE_RESTORE_SKIPPED);
            return new Rebuilt(state);
        }
        boolean written;
        try {
            written = redis.restoreIfAbsent(tenant, actorId, state, ttl);
        } catch (RuntimeException ex) {
            log.warn(MESSAGE_RESTORE_FAILED, ex.getClass().getSimpleName());
            return new Rebuilt(state);
        }
        return written ? new Rebuilt(state) : winnerOrSnapshot(tenant, actorId, state, ttl);
    }
    //The restore found a hash already there. Never return the losing snapshot when a winner exists.
    private ColdStartResult winnerOrSnapshot(TenantId tenant, ActorId actorId, ActorState state, Duration ttl) {
        try {
            Optional<ActorState> winner = redis.find(tenant, actorId, ttl);
            return winner.<ColdStartResult>map(Found::new).orElseGet(() -> new Rebuilt(state));
        } catch (ActorStateBuildException ex) {
            return invalidState();
        } catch (RuntimeException ex) {
            log.warn(MESSAGE_REREAD_FAILED, ex.getClass().getSimpleName());
            return new Rebuilt(state);
        }
    }
    private ColdStartResult fallback(TenantContext context, ActorId actorId, long deadline) {
        unavailableCounter.increment();
        log.warn(LOG_UNAVAILABLE);
        if (remaining(deadline) <= 0) {
            return new Degraded(DegradedReason.REDIS_UNAVAILABLE);
        }
        Future<ColdStartResult> future;
        try {
            future = executor.submit(inContext(context, contractMdc(), () -> {
                long start = System.nanoTime();
                long readDeadline = start + Math.min(deadline - start, hardBound.toNanos());
                ColdStartResult result = readPostgres(context, actorId, readDeadline);
                return result instanceof NoHistory ? new Degraded(DegradedReason.REDIS_UNAVAILABLE) : result;
            }));
        } catch (RejectedExecutionException ex) {
            return new Degraded(DegradedReason.EXECUTOR_SATURATED);
        }
        return await(future, deadline, true);
    }
    //Reads PostgreSQL with the retry of Rulings 199 and 210 and maps every outcome to a result.
    private ColdStartResult readPostgres(TenantContext context, ActorId actorId, long readDeadline) {
        TenantId tenant = context.tenantId();
        AtomicInteger attempts = new AtomicInteger();
        try {
            Optional<ActorState> row = retry.executeSupplier(
                    () -> readOnce(tenant, actorId, readDeadline, attempts.incrementAndGet() > 1));
            return row.<ColdStartResult>map(Rebuilt::new).orElse(NO_HISTORY);
        } catch (ActorStateBuildException ex) {
            return invalidState();
        } catch (ScoringTimeoutException ex) {
            return new Degraded(DegradedReason.REBUILD_TIMEOUT);
        } catch (RuntimeException ex) {
            if (ActorStateRebuildConfig.isStatementTimeout(ex)) {
                return new Degraded(DegradedReason.REBUILD_TIMEOUT);
            }
            log.warn(MESSAGE_POSTGRES_FAILED, ex.getClass().getSimpleName());
            return new Degraded(DegradedReason.POSTGRES_UNAVAILABLE);
        }
    }
    /*
    One attempt (Ruling 209). The rebuild service turns the deadline into the statement timeout inside its
    transaction and throws ScoringTimeoutException for a spent deadline. A second attempt needs at least the
    connection timeout left; otherwise the budget has ended and the retry stops (B3).
     */
    private Optional<ActorState> readOnce(TenantId tenant, ActorId actorId, long readDeadline, boolean secondAttempt) {
        if (secondAttempt && remaining(readDeadline) < CONNECTION_TIMEOUT.toNanos()) {
            throw new ScoringTimeoutException(MESSAGE_RETRY_SKIPPED);
        }
        return rebuild.read(tenant, actorId, readDeadline);
    }

    private void unlockQuietly(TenantId tenant, ActorId actorId, String token) {
        try {
            boolean released = redis.unlock(tenant, actorId, token);
            lockReleaseCounters.get(released ? LockRelease.RELEASED : LockRelease.NOT_OWNER).increment();
        } catch (RuntimeException ex) {
            lockReleaseCounters.get(LockRelease.FAILED).increment();
            log.warn(MESSAGE_UNLOCK_FAILED, ex.getClass().getSimpleName());
        }
    }
    private ColdStartResult invalidState() {
        invalidCounter.increment();
        log.error(MESSAGE_INVALID);
        return new Degraded(DegradedReason.STATE_INVALID);
    }
    //Waits for the task until the deadline. A timeout does not cancel the task unless cancelOnTimeout is set.
    private ColdStartResult await(Future<ColdStartResult> future, long deadline, boolean cancelOnTimeout) {
        try {
            return future.get(Math.max(remaining(deadline), 0), TimeUnit.NANOSECONDS);
        } catch (TimeoutException ex) {
            if (cancelOnTimeout) {
                future.cancel(true);
            }
            return new Degraded(DegradedReason.REBUILD_TIMEOUT);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            if (cancelOnTimeout) {
                future.cancel(true);
            }
            return new Degraded(DegradedReason.INTERRUPTED);
        } catch (ExecutionException ex) {
            // inContext catches every RuntimeException, so this is an Error or a checked failure.
            taskFailedCounter.increment();
            log.error(MESSAGE_TASK_FAILED, rootName(ex));
            return new Degraded(DegradedReason.POSTGRES_UNAVAILABLE);
        }
    }
    /*
    Wraps work so that it runs with the tenant context and the copied MDC, and clears both in finally (Rulings 193,
    198 and 211, Rules 14.2 and 17.8). An unexpected RuntimeException is logged by class name, counted and turned
    into Degraded, so the task never ends silently (Rule 17.10).
     */
    private Callable<ColdStartResult> inContext(TenantContext context, Map<String, String> mdc,
                                                Callable<ColdStartResult> work) {
        return () -> {
            try {
                if (!mdc.isEmpty()) {
                    MDC.setContextMap(mdc);
                }
                TenantContextHolder.set(context);
                return work.call();
            } catch (RuntimeException ex) {
                taskFailedCounter.increment();
                log.error(MESSAGE_TASK_FAILED, ex.getClass().getSimpleName());
                return new Degraded(DegradedReason.POSTGRES_UNAVAILABLE);
            } finally {
                TenantContextHolder.clear();
                MDC.clear();
            }
        };
    }
    //Copies only the contract mdc keys of the calling thread. Other keys never reach the task
    private static Map<String, String> contractMdc() {
        Map<String, String> copy = new HashMap<>();
        for (String key : MDC_KEYS) {
            String value = MDC.get(key);
            if (value != null) {
                copy.put(key, value);
            }
        }
        return copy;
    }
    private static String rootName(ExecutionException ex) {
        Throwable cause = ex.getCause();
        return cause == null ? ex.getClass().getSimpleName() : cause.getClass().getSimpleName();
    }
    private static long remaining(long deadline) {
        return deadline - System.nanoTime();
    }
    //plus or minus 25 percent
    private static long jittered(long base) {
        long spread = base / JITTER_DIVISOR;
        return ThreadLocalRandom.current().nextLong(base - spread, base + spread + 1);
    }
    //Waits. Returns false, with the interrupt flag set again, if the thread was interrupted.
    private static boolean pause(long nanos) {
        if (nanos <= 0) {
            return true;
        }
        try {
            TimeUnit.NANOSECONDS.sleep(nanos);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
