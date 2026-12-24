package com.trustguard.risk.repository;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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

import static org.assertj.core.api.Assertions.assertThat;

/** B-013a (Rule 8.4, Ruling 182): optimistic concurrency and atomic writes under real concurrency. */
class OptimisticConcurrencyTest {

    private static final TenantId TENANT = new TenantId("55555555-5555-4555-8555-555555555555");
    private static final Duration TTL = Duration.ofMinutes(5);
    private static final int THREADS = 16;
    private static final int WRITERS = 2;
    private static final int WRITES_PER_WRITER = 60;
    private static final int READERS = 2;
    private static final long WAIT_SECONDS = 120;

    private static LettuceConnectionFactory factory;
    private static RedisActorStateRepository repository;

    @BeforeAll
    static void connect() {
        factory = RiskRedisTestSupport.connectionFactory();
        repository = new RedisActorStateRepository(new StringRedisTemplate(factory),
                ActorStateRedisConfig.newBreaker());
    }

    @AfterAll
    static void disconnect() {
        factory.destroy();
    }

    @Test
    @DisplayName("sixteen threads all write version 0 to 1: exactly one wins and the final version is 1")
    void exactlyOneWriterWins() throws Exception {
        ActorId actor = new ActorId("actor-" + UUID.randomUUID());
        repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(0), -1, TTL);
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        CountDownLatch ready = new CountDownLatch(THREADS);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    if (repository.compareAndSet(TENANT, actor, ActorStateSamples.sample(1), 0, TTL)) {
                        winners.incrementAndGet();
                    }
                    return null;
                }));
            }
            assertThat(ready.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> future : futures) {
                future.get(WAIT_SECONDS, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(winners).hasValue(1);
        assertThat(repository.find(TENANT, actor, TTL).orElseThrow().stateVersion()).isEqualTo(1);
    }

    @Test
    @DisplayName("writers alternate two correlated states while readers read: no reader ever sees a mixed hash")
    void readersNeverSeeAMixedHash() throws Exception {
        ActorId actor = new ActorId("actor-" + UUID.randomUUID());
        repository.compareAndSet(TENANT, actor, ActorStateSamples.stateA(0), -1, TTL);
        ExecutorService pool = Executors.newFixedThreadPool(WRITERS + READERS);
        AtomicBoolean writing = new AtomicBoolean(true);
        AtomicInteger violations = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();
        try {
            List<Future<?>> writers = new ArrayList<>();
            for (int w = 0; w < WRITERS; w++) {
                writers.add(pool.submit(() -> {
                    for (int i = 0; i < WRITES_PER_WRITER; i++) {
                        boolean written = false;
                        while (!written) {
                            long version = repository.find(TENANT, actor, TTL).orElseThrow().stateVersion();
                            long next = version + 1;
                            ActorState state = next % 2 == 0 ? ActorStateSamples.stateA(next)
                                    : ActorStateSamples.stateB(next);
                            written = repository.compareAndSet(TENANT, actor, state, version, TTL);
                        }
                    }
                    return null;
                }));
            }
            List<Future<?>> readers = new ArrayList<>();
            for (int r = 0; r < READERS; r++) {
                readers.add(pool.submit(() -> {
                    while (writing.get()) {
                        Optional<ActorState> state = repository.find(TENANT, actor, TTL);
                        reads.incrementAndGet();
                        if (state.isEmpty() || !ActorStateSamples.isConsistent(state.get())) {
                            violations.incrementAndGet();
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> writer : writers) {
                writer.get(WAIT_SECONDS, TimeUnit.SECONDS);
            }
            writing.set(false);
            for (Future<?> reader : readers) {
                reader.get(WAIT_SECONDS, TimeUnit.SECONDS);
            }
        } finally {
            writing.set(false);
            pool.shutdownNow();
        }

        assertThat(reads.get()).isPositive();
        assertThat(violations).hasValue(0);
        assertThat(repository.find(TENANT, actor, TTL).orElseThrow().stateVersion())
                .isEqualTo((long) WRITERS * WRITES_PER_WRITER);
    }
}