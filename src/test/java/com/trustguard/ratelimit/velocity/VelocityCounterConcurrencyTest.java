package com.trustguard.ratelimit.velocity;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;

class VelocityCounterConcurrencyTest {

    private static final long SECOND = 1_000_000_000L;
    private static final long LONG_BUCKET = 60 * SECOND;
    private static final long START = LONG_BUCKET * 1_000_003L;
    private static final int LONG_WINDOW = 3_600;
    private static final int SHORT_WINDOW = 1;
    private static final int THREADS = 100;
    private static final int PER_THREAD = 100;
    private static final int EXPECTED = THREADS * PER_THREAD;
    private static final int SAME_KEY_THREADS = 16;
    private static final int SAME_KEY_ROUNDS = 200;
    private static final int DISTINCT_ROUNDS = 50;
    private static final int SAMPLER_ROUNDS = 50;
    private static final int MOVING_THREADS = 16;
    private static final int MOVING_PER_THREAD = 500;
    private static final long MOVING_STEP_NANOS = 1_000_000L;
    private static final int STRESS_THREADS = 16;
    private static final int STRESS_CLEANERS = 2;
    private static final int STRESS_PER_THREAD = 2_000;
    private static final int STRESS_TENANTS = 8;
    private static final int STRESS_ACTORS = 100;
    private static final int STRESS_MAX_KEYS = 200;
    private static final int STRESS_MAX_PER_TENANT = 50;
    private static final int CLEANER_BATCH = 64;
    private static final int FINAL_BATCH = InMemoryVelocityCounter.AT_CAP_BATCH;
    private static final int MAX_PASSES = 20;
    private static final int NEAR_CAP_HEADROOM = 5;
    private static final long TIMEOUT_SECONDS = 60L;
    private static final String TENANT = "tenant-a";
    private static final String ACTOR = "actor-1";
    private static final String EVENT = "login-failed";

    private final AtomicLong clock = new AtomicLong(START);

    // ---- helpers -------------------------------------------------------------------------------------------

    private static InMemoryVelocityCounter newCounter(
            int maxKeys, int maxKeysPerTenant, SimpleMeterRegistry registry, AtomicLong time) {
        return new InMemoryVelocityCounter(maxKeys, maxKeysPerTenant, registry, time::get);
    }

    // Runs the body on the given number of threads, all released together, and fails on the first error or timeout.
    private static void runInParallel(int threads, IntConsumer body) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Object>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int id = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    body.accept(id);
                    return null;
                }));
            }
            assertThat(ready.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Object> future : futures) {
                future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static double untracked(SimpleMeterRegistry registry, String reason) {
        return registry.get(InMemoryVelocityCounter.COUNTER_UNTRACKED)
                .tag(InMemoryVelocityCounter.TAG_REASON, reason)
                .counter()
                .count();
    }

    // ---- Rule 18.6 ---------------------------------------------------------------------------------------------

    @Test
    void oneHundredThreadsOfOneHundredIncrementsGiveExactlyTenThousand() throws Exception {
        InMemoryVelocityCounter counter = newCounter(10, 10, new SimpleMeterRegistry(), clock);
        AtomicInteger largest = new AtomicInteger();

        runInParallel(THREADS, id -> {
            for (int i = 0; i < PER_THREAD; i++) {
                largest.accumulateAndGet(counter.increment(TENANT, ACTOR, EVENT, LONG_WINDOW), Math::max);
            }
        });

        assertThat(counter.count(TENANT, ACTOR, EVENT, LONG_WINDOW)).isEqualTo(EXPECTED);
        assertThat(largest.get()).isEqualTo(EXPECTED);
        assertThat(counter.keyCount()).isEqualTo(1);
    }

    @Test
    void theSameHoldsWithTheRealClock() throws Exception {
        InMemoryVelocityCounter counter = new InMemoryVelocityCounter(10, 10, new SimpleMeterRegistry());

        runInParallel(THREADS, id -> {
            for (int i = 0; i < PER_THREAD; i++) {
                counter.increment(TENANT, ACTOR, EVENT, LONG_WINDOW);
            }
        });

        assertThat(counter.count(TENANT, ACTOR, EVENT, LONG_WINDOW)).isEqualTo(EXPECTED);
    }

    @Test
    void timeMovingInsideOneBucketLosesNothing() throws Exception {
        InMemoryVelocityCounter counter = newCounter(10, 10, new SimpleMeterRegistry(), clock);

        runInParallel(MOVING_THREADS, id -> {
            for (int i = 0; i < MOVING_PER_THREAD; i++) {
                clock.addAndGet(MOVING_STEP_NANOS);
                counter.increment(TENANT, ACTOR, EVENT, LONG_WINDOW);
            }
        });

        assertThat(counter.count(TENANT, ACTOR, EVENT, LONG_WINDOW)).isEqualTo(MOVING_THREADS * MOVING_PER_THREAD);
    }

    // ---- admission under contention (Rulings 229, 235) -------------------------------------------------------

    @Test
    void sixteenThreadsOnOneKeyAtTheLastSlotAreNeverRefused() throws Exception {
        for (int round = 0; round < SAME_KEY_ROUNDS; round++) {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            InMemoryVelocityCounter counter = newCounter(1, 1, registry, clock);
            AtomicInteger refused = new AtomicInteger();

            runInParallel(SAME_KEY_THREADS, id -> {
                if (counter.increment(TENANT, ACTOR, EVENT, LONG_WINDOW) == 0) {
                    refused.incrementAndGet();
                }
            });

            assertThat(refused.get()).as("round " + round).isZero();
            assertThat(counter.count(TENANT, ACTOR, EVENT, LONG_WINDOW)).isEqualTo(SAME_KEY_THREADS);
            assertThat(counter.keyCount()).isEqualTo(1);
            assertThat(untracked(registry, InMemoryVelocityCounter.REASON_GLOBAL)).isZero();
            assertThat(untracked(registry, InMemoryVelocityCounter.REASON_TENANT)).isZero();
        }
    }

    @Test
    void sixteenDistinctKeysAtTheLastSlotAdmitExactlyOne() throws Exception {
        for (int round = 0; round < DISTINCT_ROUNDS; round++) {
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            InMemoryVelocityCounter counter = newCounter(1, 1, registry, clock);
            AtomicInteger admitted = new AtomicInteger();

            runInParallel(SAME_KEY_THREADS, id -> {
                if (counter.increment("tenant-" + id, ACTOR, EVENT, LONG_WINDOW) > 0) {
                    admitted.incrementAndGet();
                }
            });

            assertThat(admitted.get()).as("round " + round).isEqualTo(1);
            assertThat(counter.keyCount()).isEqualTo(1);
            assertThat(counter.reservedKeys()).isEqualTo(1);
            assertThat(counter.tenantEntryCount()).isEqualTo(1);
            assertThat(untracked(registry, InMemoryVelocityCounter.REASON_GLOBAL))
                    .isEqualTo(SAME_KEY_THREADS - 1.0);
        }
    }

    @Test
    void theTenantMapNeverHoldsMoreThanTheReservedKeysWhileThreadsRace() throws Exception {
        for (int round = 0; round < SAMPLER_ROUNDS; round++) {
            InMemoryVelocityCounter counter = newCounter(1, 1, new SimpleMeterRegistry(), clock);
            AtomicInteger admitted = new AtomicInteger();
            AtomicInteger highestEntries = new AtomicInteger();
            AtomicBoolean finished = new AtomicBoolean();
            Thread sampler = new Thread(() -> {
                while (!finished.get()) {
                    highestEntries.accumulateAndGet(counter.tenantEntryCount(), Math::max);
                }
            });
            sampler.setDaemon(true);
            sampler.start();

            try {
                runInParallel(SAME_KEY_THREADS, id -> {
                    if (counter.increment("tenant-" + id, "actor-" + id, EVENT, LONG_WINDOW) > 0) {
                        admitted.incrementAndGet();
                    }
                });
            } finally {
                finished.set(true);
                sampler.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            }

            assertThat(highestEntries.get()).as("round " + round).isLessThanOrEqualTo(1);
            assertThat(counter.tenantEntryCount()).isEqualTo(1);
            assertThat(admitted.get()).isEqualTo(1);
        }
    }

    // ---- saturation (Ruling 232) -----------------------------------------------------------------------------

    @Test
    void concurrentIncrementsNearTheCapSaturateAndNeverGoNegative() throws Exception {
        InMemoryVelocityCounter counter = newCounter(10, 10, new SimpleMeterRegistry(), clock);
        counter.incrementBy(TENANT, ACTOR, EVENT, LONG_WINDOW, Integer.MAX_VALUE - NEAR_CAP_HEADROOM);
        AtomicInteger smallest = new AtomicInteger(Integer.MAX_VALUE);

        runInParallel(SAME_KEY_THREADS, id -> {
            for (int i = 0; i < PER_THREAD; i++) {
                smallest.accumulateAndGet(counter.increment(TENANT, ACTOR, EVENT, LONG_WINDOW), Math::min);
            }
        });

        assertThat(counter.count(TENANT, ACTOR, EVENT, LONG_WINDOW)).isEqualTo(Integer.MAX_VALUE);
        assertThat(smallest.get()).isGreaterThanOrEqualTo(Integer.MAX_VALUE - NEAR_CAP_HEADROOM);
    }

    // ---- stress under cap pressure (Rulings 224, 230, 231) ---------------------------------------------------

    @Test
    void stressUnderCapPressureKeepsEveryCountExactAndReturnsToZero() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        InMemoryVelocityCounter counter = newCounter(STRESS_MAX_KEYS, STRESS_MAX_PER_TENANT, registry, clock);
        AtomicBoolean finished = new AtomicBoolean();
        List<Thread> cleaners = new ArrayList<>();
        for (int i = 0; i < STRESS_CLEANERS; i++) {
            Thread cleaner = new Thread(() -> {
                while (!finished.get()) {
                    counter.cleanupPass(CLEANER_BATCH);
                }
            });
            cleaner.setDaemon(true);
            cleaners.add(cleaner);
            cleaner.start();
        }

        try {
            runInParallel(STRESS_THREADS, id -> {
                for (int i = 0; i < STRESS_PER_THREAD; i++) {
                    clock.addAndGet(MOVING_STEP_NANOS);
                    int tenant = (id + i) % STRESS_TENANTS;
                    int actor = (id * 31 + i * 7) % STRESS_ACTORS;
                    counter.increment("tenant-" + tenant, "actor-" + actor, EVENT, SHORT_WINDOW);
                }
            });
        } finally {
            finished.set(true);
            for (Thread cleaner : cleaners) {
                cleaner.join(TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
            }
        }

        int perTenantTotal = 0;
        for (int tenant = 0; tenant < STRESS_TENANTS; tenant++) {
            int used = counter.tenantKeyCount("tenant-" + tenant);
            assertThat(used).isLessThanOrEqualTo(STRESS_MAX_PER_TENANT);
            perTenantTotal += used;
        }
        assertThat(counter.keyCount()).isLessThanOrEqualTo(STRESS_MAX_KEYS);
        assertThat(counter.reservedKeys()).isEqualTo(counter.keyCount());
        assertThat(perTenantTotal).isEqualTo(counter.keyCount());
        assertThat(counter.tenantEntryCount()).isLessThanOrEqualTo(counter.keyCount());

        clock.addAndGet(10 * SECOND);
        for (int pass = 0; pass < MAX_PASSES && counter.keyCount() > 0; pass++) {
            counter.cleanupPass(FINAL_BATCH);
        }

        assertThat(counter.keyCount()).isZero();
        assertThat(counter.reservedKeys()).isZero();
        assertThat(counter.tenantEntryCount()).isZero();
    }
}