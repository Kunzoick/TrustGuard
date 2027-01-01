package com.trustguard.ratelimit.velocity;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The in-memory VelocityCounter (Rules 8.6 and 8.7, Rulings 214 to 237): a bucketed sliding window per
 * (tenant, actor, event type, window) key. There are no synchronized blocks and no Lock anywhere in this module.
 *
 * <p>LIMITATION FOR MORE THAN ONE INSTANCE (Rule 8.7). The counters live in the memory of one application instance.
 * They are lost on a restart. An actor whose requests are split across two instances is undercounted on each of
 * them. Running more than one instance therefore requires VELOCITY_BACKEND=redis BEFORE deployment. Until the Redis
 * counter exists (V2) the platform runs one instance, and the deployment gate stays operational (debt F12).
 *
 * <p>Window and precision (Ruling 216, amended). A window is cut into 60 buckets of
 * bucketNanos = floor(windowSeconds * 10^9 / 60) nanoseconds, and slot = floorDiv(nowNanos, bucketNanos) (nanoTime
 * can be negative). A count adds the buckets whose slot is in (currentSlot - 60, currentSlot]. Sixty buckets are
 * never longer than the window, so an event is NEVER counted at or after windowSeconds. It stops counting less than
 * bucketNanos + 60 ns early, about windowSeconds / 60.
 *
 * <p>Buckets (Ruling 217). The 60 buckets of a key are a ring in an AtomicReferenceArray. A bucket is an immutable
 * slot number with an AtomicLong. A bucket of an older slot is replaced by compare-and-set, never locked. A thread
 * whose slot is OLDER than the one in the ring neither replaces it nor adds its event: the same ring position means
 * a difference of at least 60 slots, so that event is already outside the window (Ruling 227). A bucket never
 * exceeds Integer.MAX_VALUE (Ruling 232), so the sum of 60 buckets always fits a long and the result is never
 * negative; the public result saturates at Integer.MAX_VALUE.
 *
 * <p>Admission of a new key (Rulings 229 to 231 and 235). A counter is created already holding its first event, by
 * ConcurrentHashMap.computeIfAbsent. The mapping function reserves the GLOBAL slot first and then the TENANT slot,
 * and returns null if either is refused; a refused tenant reservation gives the global slot back at once. When both
 * limits would refuse, the reason is global. So two threads asking for the same key never both reserve; the loser
 * simply finds the winner's counter and adds to it, and a same-key caller is never refused because of another
 * thread's reservation. A published counter is never empty, so a cleanup pass cannot remove it before its first
 * event. The mapping function is short and never touches the counter map. A reservation is otherwise given back
 * only by the cleanup, after remove(key, counter) returned true.
 *
 * <p>Memory bound (Rulings 219, 224 to 226, 230). The key count is limited for all tenants together (maxKeys) and
 * for each tenant (maxKeysPerTenant), so one tenant cannot use up the memory of the others. A refused event is NOT
 * tracked: increment returns 0 (fail-open; alert on the counter ratelimit.velocity.untracked, tag reason = tenant or
 * global). A caller must treat 0 as "unknown", not as "no events". When a limit refuses an event, one larger cleanup
 * pass runs (at most once per second, by the time source) and the reservation is tried once more. One WARN per
 * minute is logged for the global limit. Under heavy contention exactly at a limit, an event can be refused a moment
 * early, because a failed reservation is visible to others for a short time. The per-tenant counts live in a map
 * that is changed ONLY by compute and computeIfPresent, and an entry is removed when it reaches zero. The tenant
 * map is bounded by maxKeys: a tenant entry exists only for a reserved key, because the tenant slot is taken after
 * the global slot succeeded. maxKeys itself is at most 10,000,000, so no count can wrap (Ruling 237). The gauge
 * ratelimit.velocity.keys reports the number of keys.
 *
 * <p>Cleanup (Ruling 219, amended by 229). There is no scheduler. Every 256th increment inspects at most 64 entries
 * from a rolling iterator and removes the entries with no bucket inside their own window. Only one thread runs a
 * pass at a time: a try-guard (an AtomicBoolean taken with compareAndSet and released in finally), not a lock.
 * RESIDUAL RACE (Ruling 236), documented and not eliminated: an EXISTING counter that has been idle longer than its
 * window can be removed while several calls for that same key hold it. The events of those calls, at most the number
 * of concurrent calls for that key at that instant, are written to the detached counter and lost. It needs the key to
 * be idle for a whole window and the cleanup to inspect exactly that key at that instant, and it undercounts by that
 * number for at most one window. It is fail-open for V1; the Redis backend (V2) removes it (debt F16).
 *
 * <p>Shared mutable state (Rule 17.9, Ruling 234) and the mechanism that protects each piece:
 * <ul>
 *   <li>counters (key to WindowCounter): ConcurrentHashMap; entries are created by computeIfAbsent and removed by
 *       remove(key, counter);</li>
 *   <li>the ring of a WindowCounter: AtomicReferenceArray, buckets replaced by compare-and-set;</li>
 *   <li>the count of a bucket: AtomicLong, updated with a saturating updateAndGet;</li>
 *   <li>tenantKeys (tenant to number of keys): ConcurrentHashMap, changed only by compute and
 *       computeIfPresent, entry removed at zero, an entry exists only for a reserved key;</li>
 *   <li>globalKeys: AtomicInteger, incremented and undone on a refusal;</li>
 *   <li>the cleanup guard and the rolling iterator: AtomicBoolean try-guard; the iterator is touched only by the
 *       thread that holds the guard;</li>
 *   <li>lastAtCapPass and lastWarning: two AtomicLong taken with compareAndSet;</li>
 *   <li>increments: AtomicLong, used only to trigger the periodic cleanup.</li>
 * </ul>
 *
 * <p>Memory estimate, UNVERIFIED (debt F14 includes a heap measurement): about 3 KB for a key with all 60 buckets in
 * use (60 buckets of about 40 bytes, about 260 bytes for the ring and the map entry, up to about 600 bytes of key
 * text). 50,000 keys is therefore at most about 150 MB in the worst case. Typical keys use far fewer buckets.
 *
 * <p>Callers must pass trusted window and event-type constants, never user input, because every distinct
 * (eventType, window) pair is a separate key that uses quota (debt F15).
 */
public final class InMemoryVelocityCounter implements VelocityCounter{
    //The name of the counter of events that were not tracked
    public static final String COUNTER_UNTRACKED = "ratelimit.velocity.untracked";
    // The name of the gauge of the number of keys.
    public static final String GAUGE_KEYS = "ratelimit.velocity.keys";
    // The tag of the untracked counter.
    public static final String TAG_REASON = "reason";
    // The tag value for the per-tenant limit.
    public static final String REASON_TENANT = "tenant";
    // The tag value for the global limit.
    public static final String REASON_GLOBAL = "global";
    // The fixed text of the WARN at the global limit.
    public static final String LOG_AT_CAP = "Velocity counter is at its key limit; new keys are not tracked.";

    static final int BUCKETS = 60;
    static final int CLEANUP_EVERY = 256;
    static final int CLEANUP_BATCH = 64;
    static final int AT_CAP_BATCH = 1_024;
    static final int MAX_ID_LENGTH = 256;
    static final int MAX_EVENT_TYPE_LENGTH = 64;
    static final int MIN_WINDOW_SECONDS = 1;
    static final int MAX_WINDOW_SECONDS = 86_400;
    static final int MAX_KEYS_LIMIT = 10_000_000;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final long AT_CAP_INTERVAL_NANOS = NANOS_PER_SECOND;
    private static final long WARN_INTERVAL_NANOS = 60 * NANOS_PER_SECOND;
    private static final long NEVER = Long.MIN_VALUE;
    private static final long MAX_COUNT = Integer.MAX_VALUE;
    private static final String MESSAGE_TENANT_ID =
            "tenantId must not be blank and at most " + MAX_ID_LENGTH + " characters.";
    private static final String MESSAGE_ACTOR_ID =
            "actorId must not be blank and at most " + MAX_ID_LENGTH + " characters.";
    private static final String MESSAGE_EVENT_TYPE =
            "eventType must not be blank and at most " + MAX_EVENT_TYPE_LENGTH + " characters.";
    private static final String MESSAGE_WINDOW =
            "windowSeconds must be between " + MIN_WINDOW_SECONDS + " and " + MAX_WINDOW_SECONDS + ".";
    private static final String MESSAGE_DELTA = "delta must be between 1 and " + Integer.MAX_VALUE + ".";
    private static final String MESSAGE_LIMITS = "The key limits must be at least 1, the global limit at most "
            + MAX_KEYS_LIMIT + " and the tenant limit at most the global limit.";
    private static final Logger LOG = LoggerFactory.getLogger(InMemoryVelocityCounter.class);

    private final ConcurrentHashMap<VelocityKey, WindowCounter> counters= new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> tenantKeys = new ConcurrentHashMap<>();
    private final AtomicInteger globalKeys= new AtomicInteger();
    private final AtomicLong increments= new AtomicLong();
    private final AtomicBoolean cleaning= new AtomicBoolean();
    private final AtomicLong lastAtCapPass= new AtomicLong(NEVER);
    private final AtomicLong lastWarning= new AtomicLong(NEVER);
    //used only by the thread that holds the cleaning guard.
    private volatile Iterator<Map.Entry<VelocityKey, WindowCounter>> rolling;
    private final int maxKeys;
    private final int maxKeysPerTenant;
    private final LongSupplier nanos;
    private final Counter untrackedByTenant;
    private final Counter untrackedByGlobal;

    //creates te counter with the real nanoSecond clock
    public InMemoryVelocityCounter(int maxKeys, int maxKeysPerTenant, MeterRegistry registry) {
        this(maxKeys, maxKeysPerTenant, registry, System::nanoTime);
    }
    // Ruling 220: the second constructor takes the time source, so tests use a fake and never sleep.
    InMemoryVelocityCounter(int maxKeys, int maxKeysPerTenant, MeterRegistry registry, LongSupplier nanos) {
        if (maxKeys < 1 || maxKeys > MAX_KEYS_LIMIT || maxKeysPerTenant < 1 || maxKeysPerTenant > maxKeys) {
            throw new IllegalArgumentException(MESSAGE_LIMITS);
        }
        this.maxKeys = maxKeys;
        this.maxKeysPerTenant = maxKeysPerTenant;
        this.nanos = Objects.requireNonNull(nanos);
        Objects.requireNonNull(registry);
        this.untrackedByTenant = Counter.builder(COUNTER_UNTRACKED).tag(TAG_REASON, REASON_TENANT).register(registry);
        this.untrackedByGlobal = Counter.builder(COUNTER_UNTRACKED).tag(TAG_REASON, REASON_GLOBAL).register(registry);
        Gauge.builder(GAUGE_KEYS, counters, Map::size).register(registry);
    }
    @Override
    public int increment(String tenantId, String actorId, String eventType, int windowSeconds){
        return incrementBy(tenantId, actorId, eventType, windowSeconds, 1L);
    }
    @Override
    public int count(String tenantId, String actorId, String eventType, int windowSeconds){
        validate(tenantId, actorId, eventType, windowSeconds);
        WindowCounter counter =  counters.get(new VelocityKey(tenantId, actorId, eventType, windowSeconds));
        if(counter== null){
            return 0;
        }
        return clamp(counter.sum(slotOf(nanos.getAsLong(), windowSeconds)));
    }
    //The seam of the saturation test: increment is incrementBy with a delta of 1
    int incrementBy(String tenantId, String actorId, String eventType, int windowSeconds, long delta) {
        validate(tenantId, actorId, eventType, windowSeconds);
        if (delta < 1L || delta > MAX_COUNT) {
            throw new IllegalArgumentException(MESSAGE_DELTA);
        }
        long now = nanos.getAsLong();
        long slot = slotOf(now, windowSeconds);
        int result = record(new VelocityKey(tenantId, actorId, eventType, windowSeconds), slot, delta, now);
        if (increments.incrementAndGet() % CLEANUP_EVERY == 0) {
            runCleanup(CLEANUP_BATCH, now);
        }
        return result;
    }
    // Adds the event and returns the count, or 0 if the key could not be tracked.
    private int record(VelocityKey key, long slot, long delta, long now) {
        WindowCounter existing = counters.get(key);
        if (existing != null) {
            existing.add(slot, delta);
            return clamp(existing.sum(slot));
        }
        return admit(key, slot, delta, now);
    }
    // Ruling 229: the counter is created with its first event inside it, by computeIfAbsent.
    private int admit(VelocityKey key, long slot, long delta, long now) {
        Admission last = new Admission();
        WindowCounter counter = tryCreate(key, slot, delta, last);
        if (counter == null) {
            makeRoom(now);
            last = new Admission();
            counter = tryCreate(key, slot, delta, last);
        }
        if (counter == null) {
            refuse(last.refusal, now);
            return 0;
        }
        if (!last.created) {
            counter.add(slot, delta);
        }
        return clamp(counter.sum(slot));
    }
    private WindowCounter tryCreate(VelocityKey key, long slot, long delta, Admission admission){
        return counters.computeIfAbsent(key, k -> create(k, slot, delta, admission));
    }
    // The mapping function: short, runs in the calling thread, never touches the counters map.
    private WindowCounter create(VelocityKey key, long slot, long delta, Admission admission) {
        Refusal refusal = reserve(key.tenantId());
        if (refusal != Refusal.NONE) {
            admission.refusal = refusal;
            return null;
        }
        admission.created = true;
        return new WindowCounter(slot, delta);
    }
    // Ruling 235: the global slot first, then the tenant slot, so a tenant entry exists only for a reserved key.
    // When both limits would refuse, the reason is GLOBAL.
    private Refusal reserve(String tenantId) {
        if (globalKeys.incrementAndGet() > maxKeys) {
            globalKeys.decrementAndGet();
            return Refusal.GLOBAL;
        }
        if (!reserveTenant(tenantId)) {
            globalKeys.decrementAndGet();
            return Refusal.TENANT;
        }
        return Refusal.NONE;
    }
    // Ruling 230: every change of the tenant map goes through compute; a refusal never inserts an entry.
    private boolean reserveTenant(String tenantId) {
        boolean[] admitted = new boolean[1];
        tenantKeys.compute(tenantId, (id, current) -> {
            int used = current == null ? 0 : current;
            if (used >= maxKeysPerTenant) {
                return current;
            }
            admitted[0] = true;
            return used + 1;
        });
        return admitted[0];
    }
    // Ruling 230: the entry is removed when its value reaches zero, so the map holds only tenants with keys.
    private void releaseTenant(String tenantId) {
        tenantKeys.computeIfPresent(tenantId, (id, used) -> used <= 1 ? null : used - 1);
    }
    private void release(String tenantId){
        releaseTenant(tenantId);
        globalKeys.decrementAndGet();
    }
    // Rulings 226 and 231: one larger pass through the same guard, at most once per second, for both refusals.
    private void makeRoom(long now) {
        if (tryTake(lastAtCapPass, now, AT_CAP_INTERVAL_NANOS)) {
            runCleanup(AT_CAP_BATCH, now);
        }
    }
    private void refuse(Refusal refusal, long now) {
        if (refusal == Refusal.TENANT) {
            untrackedByTenant.increment();
            return;
        }
        untrackedByGlobal.increment();
        if (tryTake(lastWarning, now, WARN_INTERVAL_NANOS)) {
            LOG.warn(LOG_AT_CAP);
        }
    }
    // Takes the right to act once per interval, by the given time source, without a lock.
    private static boolean tryTake(AtomicLong last, long now, long intervalNanos) {
        long seen = last.get();
        if (seen != NEVER && now - seen < intervalNanos) {
            return false;
        }
        return last.compareAndSet(seen, now);
    }
    // Inspects at most batch entries of the rolling iterator. Only the thread that holds the guard runs it.
    private void runCleanup(int batch, long now) {
        if (!cleaning.compareAndSet(false, true)) {
            return;
        }
        try {
            Iterator<Map.Entry<VelocityKey, WindowCounter>> iterator = rolling;
            boolean restarted = false;
            int inspected = 0;
            while (inspected < batch) {
                if (iterator == null || !iterator.hasNext()) {
                    if (restarted) {
                        break;
                    }
                    iterator = counters.entrySet().iterator();
                    rolling = iterator;
                    restarted = true;
                    continue;
                }
                Map.Entry<VelocityKey, WindowCounter> entry = iterator.next();
                inspected++;
                VelocityKey key = entry.getKey();
                WindowCounter counter = entry.getValue();
                if (!counter.hasLiveBucket(slotOf(now, key.windowSeconds()))) {
                    removeIdle(key, counter);
                }
            }
        } finally {
            cleaning.set(false);
        }
    }
    // The reservations are given back only if this call really removed the counter (Ruling 224).
    private void removeIdle(VelocityKey key, WindowCounter counter) {
        if (counters.remove(key, counter)) {
            release(key.tenantId());
        }
    }
    // Test seam: runs one cleanup pass now (the production passes are every 256th increment and at the limit).
    void cleanupPass(int batch) {
        runCleanup(batch, nanos.getAsLong());
    }
    // Test seam: the number of counters in the map.
    int keyCount() {
        return counters.size();
    }
    // Test seam: the global reservations; equals keyCount() when no call is running.
    int reservedKeys() {
        return globalKeys.get();
    }
    // Test seam: the reservations of one tenant.
    int tenantKeyCount(String tenantId) {
        return tenantKeys.getOrDefault(tenantId, 0);
    }
    // Test seam: the number of entries in the tenant map (only tenants with at least one key).
    int tenantEntryCount() {
        return tenantKeys.size();
    }
    private static long bucketNanos(int windowSeconds) {
        return windowSeconds * NANOS_PER_SECOND / BUCKETS;
    }
    private static long slotOf(long nowNanos, int windowSeconds) {
        return Math.floorDiv(nowNanos, bucketNanos(windowSeconds));
    }
    private static int clamp(long total) {
        return (int) Math.min(total, Integer.MAX_VALUE);
    }
    private static void validate(String tenantId, String actorId, String eventType, int windowSeconds) {
        requireText(tenantId, MAX_ID_LENGTH, MESSAGE_TENANT_ID);
        requireText(actorId, MAX_ID_LENGTH, MESSAGE_ACTOR_ID);
        requireText(eventType, MAX_EVENT_TYPE_LENGTH, MESSAGE_EVENT_TYPE);
        if (windowSeconds < MIN_WINDOW_SECONDS || windowSeconds > MAX_WINDOW_SECONDS) {
            throw new IllegalArgumentException(MESSAGE_WINDOW);
        }
    }
    private static void requireText(String value, int maxLength, String message) {
        if (value == null || value.isBlank() || value.length() > maxLength) {
            throw new IllegalArgumentException(message);
        }
    }
    private enum Refusal {
        NONE, TENANT, GLOBAL
    }
    // Passes the outcome out of the mapping function. Used by one thread only.
    private static final class Admission {
        private Refusal refusal = Refusal.NONE;
        private boolean created;
    }
    // The 60 buckets of one key. It is created holding its first event, so it is never empty once published.
    private static final class WindowCounter {
        private final AtomicReferenceArray<Bucket> ring = new AtomicReferenceArray<>(BUCKETS);
        WindowCounter(long slot, long delta) {
            ring.set(indexOf(slot), new Bucket(slot, Math.min(delta, MAX_COUNT)));
        }
        private static int indexOf(long slot) {
            return Math.floorMod(slot, BUCKETS);
        }
        void add(long slot, long delta) {
            int index = indexOf(slot);
            while (true) {
                Bucket current = ring.get(index);
                if (current != null && current.slot == slot) {
                    current.count.updateAndGet(value -> Math.min(value + delta, MAX_COUNT));
                    return;
                }
                if (current != null && current.slot > slot) {
                    return;
                }
                if (ring.compareAndSet(index, current, new Bucket(slot, Math.min(delta, MAX_COUNT)))) {
                    return;
                }
            }
        }
        long sum(long currentSlot) {
            long total = 0;
            for (int i = 0; i < BUCKETS; i++) {
                Bucket bucket = ring.get(i);
                if (bucket != null && bucket.slot > currentSlot - BUCKETS && bucket.slot <= currentSlot) {
                    total += bucket.count.get();
                }
            }
            return total;
        }
        boolean hasLiveBucket(long currentSlot) {
            for (int i = 0; i < BUCKETS; i++) {
                Bucket bucket = ring.get(i);
                if (bucket != null && bucket.slot > currentSlot - BUCKETS) {
                    return true;
                }
            }
            return false;
        }
    }
    // One slot of the ring: an immutable slot number and its count.
    private static final class Bucket {
        private final long slot;
        private final AtomicLong count;

        Bucket(long slot, long initialCount) {
            this.slot = slot;
            this.count = new AtomicLong(initialCount);
        }
    }
}
