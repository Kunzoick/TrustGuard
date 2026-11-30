package com.trustguard.infrastructure.messaging;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import com.trustguard.infrastructure.messaging.OutboxPollerRepository.BatchResult;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.Outcome;
import com.trustguard.infrastructure.messaging.OutboxPollerRepository.RowHandler;

import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B-011a AC 6, the claim repository against real PostgreSQL, connecting as trustguard_platform. The superuser only
 * seeds and reads. Timing is compared against the database clock with a tolerance (Ruling 141).
 */
class OutboxPollerRepositoryTest {

    private static final String SUPERUSER = "trustguard";
    private static final String PLATFORM_USER = "trustguard_platform";
    private static final String TEST_PASSWORD = "test-only-not-for-production";
    private static final String APP_PASSWORD = "trustguard_app_dev";
    private static final String PENDING = "PENDING";
    private static final String PUBLISHED = "PUBLISHED";
    private static final String FAILED = "FAILED";
    private static final long[] EXPECTED_BACKOFF_SECONDS = {2, 4, 8, 16};
    /** The delay is measured a few milliseconds after the write, so the window below the expected value is small. */
    private static final double BACKOFF_TOLERANCE_SECONDS = 1.5;
    private static final double CLOCK_TOLERANCE_SECONDS = 30.0;
    private static final int TOTAL_ROWS = 20;
    private static final int HALF_BATCH = 10;
    private static final int MAX_DRAIN_BATCHES = 10;
    private static final long WAIT_SECONDS = 60;
    private static final long LATCH_SECONDS = 10;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("trustguard_outbox_poller")
            .withUsername(SUPERUSER)
            .withPassword(SUPERUSER);

    private static final JdbcTemplate ADMIN;
    private static final DriverManagerDataSource PLATFORM_SOURCE;

    static {
        POSTGRES.start();
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .placeholders(Map.of("trustguardAppPassword", APP_PASSWORD,
                        "trustguardAuthResolverPassword", TEST_PASSWORD,
                        "trustguardPlatformPassword", TEST_PASSWORD))
                .load().migrate();
        DriverManagerDataSource admin = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
        ADMIN = new JdbcTemplate(admin);
        PLATFORM_SOURCE = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), PLATFORM_USER, TEST_PASSWORD);
    }

    /** A seeded outbox row. */
    private record Seed(UUID id, UUID tenantId, UUID eventId) {
    }

    private UUID tenantId;
    private OffsetDateTime base;

    @BeforeEach
    void emptyTheOutboxAndSeedATenant() {
        ADMIN.update("DELETE FROM outbox_events");
        tenantId = UUID.randomUUID();
        ADMIN.update("INSERT INTO tenants (id, name, category) VALUES (?, ?, 'GENERAL')", tenantId,
                "tenant-" + tenantId);
        base = OffsetDateTime.now().minusMinutes(10);
    }

    // ---------- helpers ----------

    private static OutboxPollerRepository repository(int batchSize) {
        return new OutboxPollerRepository(PLATFORM_SOURCE,
                new OutboxProperties(5, Duration.ofSeconds(2), batchSize));
    }

    private Seed seed(String status, int retryCount, int createdOffsetSeconds, OffsetDateTime nextAttemptAt,
                      String payload) {
        UUID id = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        ADMIN.update("INSERT INTO outbox_events (id, tenant_id, event_id, event_received_at, payload, status, "
                        + "retry_count, created_at, next_attempt_at) VALUES (?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, "
                        + "CAST(? AS timestamptz))", id, tenantId, eventId, base, payload, status, retryCount,
                base.plusSeconds(createdOffsetSeconds), nextAttemptAt);
        return new Seed(id, tenantId, eventId);
    }

    private Seed pending(int createdOffsetSeconds) {
        return seed(PENDING, 0, createdOffsetSeconds, null, "{}");
    }

    private static String statusOf(Seed seed) {
        return ADMIN.queryForObject("SELECT status FROM outbox_events WHERE id = ?", String.class, seed.id());
    }

    private static int retryCountOf(Seed seed) {
        return ADMIN.queryForObject("SELECT retry_count FROM outbox_events WHERE id = ?", Integer.class, seed.id());
    }

    private static RowHandler always(Outcome outcome, List<UUID> seen) {
        return row -> {
            seen.add(row.eventId());
            return outcome;
        };
    }

    // ---------- eligibility ----------

    @Test
    @DisplayName("only PENDING rows that are due are claimed, oldest first; FAILED, PUBLISHED and future rows are left")
    void onlyDuePendingRowsAreClaimedInOrder() {
        Seed second = seed(PENDING, 0, 2, OffsetDateTime.now().minusMinutes(1), "{}");
        Seed first = pending(1);
        Seed future = seed(PENDING, 0, 3, OffsetDateTime.now().plusHours(1), "{}");
        Seed failed = seed(FAILED, 5, 4, null, "{}");
        Seed published = seed(PUBLISHED, 0, 5, null, "{}");
        List<UUID> seen = new ArrayList<>();

        BatchResult result = repository(20).processBatch(always(Outcome.PUBLISHED, seen));

        assertThat(seen).containsExactly(first.eventId(), second.eventId());
        assertThat(result.claimed()).isEqualTo(2);
        assertThat(result.published()).isEqualTo(2);
        assertThat(statusOf(future)).isEqualTo(PENDING);
        assertThat(statusOf(failed)).isEqualTo(FAILED);
        assertThat(statusOf(published)).isEqualTo(PUBLISHED);
    }

    @Test
    @DisplayName("the batch size limits the claim and the rest stays PENDING")
    void theBatchSizeLimitsTheClaim() {
        List<Seed> seeds = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            seeds.add(pending(i));
        }
        List<UUID> seen = new ArrayList<>();

        BatchResult result = repository(3).processBatch(always(Outcome.PUBLISHED, seen));

        assertThat(seen).containsExactly(seeds.get(0).eventId(), seeds.get(1).eventId(), seeds.get(2).eventId());
        assertThat(result.claimed()).isEqualTo(3);
        assertThat(statusOf(seeds.get(3))).isEqualTo(PENDING);
        assertThat(statusOf(seeds.get(4))).isEqualTo(PENDING);
    }

    @Test
    @DisplayName("an empty outbox gives an empty result")
    void anEmptyOutboxGivesAnEmptyResult() {
        BatchResult result = repository(20).processBatch(row -> Outcome.PUBLISHED);

        assertThat(result.claimed()).isZero();
        assertThat(result.brokerUnavailable()).isFalse();
        assertThat(result.failedRows()).isEmpty();
    }

    // ---------- outcomes ----------

    @Test
    @DisplayName("PUBLISHED sets the status and published_at from the database clock")
    void publishedSetsStatusAndTime() {
        Seed row = pending(1);

        BatchResult result = repository(20).processBatch(r -> Outcome.PUBLISHED);

        assertThat(result.published()).isEqualTo(1);
        assertThat(statusOf(row)).isEqualTo(PUBLISHED);
        Boolean recent = ADMIN.queryForObject("SELECT published_at IS NOT NULL AND abs(extract(epoch FROM "
                        + "(clock_timestamp() - published_at))) < ? FROM outbox_events WHERE id = ?", Boolean.class,
                CLOCK_TOLERANCE_SECONDS, row.id());
        assertThat(recent).isTrue();
    }

    @Test
    @DisplayName("RETRY counts a failed attempt and schedules 2, 4, 8 and 16 seconds ahead; the fifth is FAILED")
    void retryBacksOffAndTheFifthFailureIsFailed() {
        Seed row = pending(1);

        for (int failure = 1; failure <= EXPECTED_BACKOFF_SECONDS.length; failure++) {
            ADMIN.update("UPDATE outbox_events SET next_attempt_at = NULL WHERE id = ?", row.id());

            BatchResult result = repository(20).processBatch(r -> Outcome.RETRY);

            assertThat(result.retried()).isEqualTo(1);
            assertThat(statusOf(row)).isEqualTo(PENDING);
            assertThat(retryCountOf(row)).isEqualTo(failure);
            long expected = EXPECTED_BACKOFF_SECONDS[failure - 1];
            Double ahead = ADMIN.queryForObject("SELECT extract(epoch FROM (next_attempt_at - clock_timestamp())) "
                    + "FROM outbox_events WHERE id = ?", Double.class, row.id());
            assertThat(ahead).as("backoff after failure " + failure)
                    .isBetween(expected - BACKOFF_TOLERANCE_SECONDS, (double) expected);
        }
        ADMIN.update("UPDATE outbox_events SET next_attempt_at = NULL WHERE id = ?", row.id());

        BatchResult last = repository(20).processBatch(r -> Outcome.RETRY);

        assertThat(statusOf(row)).isEqualTo(FAILED);
        assertThat(retryCountOf(row)).isEqualTo(5);
        assertThat(last.failed()).isEqualTo(1);
        assertThat(last.retried()).isZero();
        assertThat(last.failedRows()).containsExactly(new OutboxPollerRepository.FailedRow(tenantId, row.eventId()));
    }

    @Test
    @DisplayName("a row that is not due yet after a RETRY is not claimed again")
    void aRetriedRowWaitsForItsBackoff() {
        pending(1);
        repository(20).processBatch(r -> Outcome.RETRY);
        List<UUID> seen = new ArrayList<>();

        BatchResult again = repository(20).processBatch(always(Outcome.PUBLISHED, seen));

        assertThat(again.claimed()).isZero();
        assertThat(seen).isEmpty();
    }

    @Test
    @DisplayName("BROKER_UNAVAILABLE stops the batch, commits what is done and leaves the rest untouched")
    void brokerUnavailableLeavesTheRestUntouched() {
        Seed first = pending(1);
        Seed second = pending(2);
        Seed third = pending(3);
        AtomicInteger handled = new AtomicInteger();

        BatchResult result = repository(20).processBatch(row -> handled.incrementAndGet() == 1
                ? Outcome.PUBLISHED : Outcome.BROKER_UNAVAILABLE);

        assertThat(handled).hasValue(2);
        assertThat(result.brokerUnavailable()).isTrue();
        assertThat(result.claimed()).isEqualTo(3);
        assertThat(result.published()).isEqualTo(1);
        assertThat(statusOf(first)).isEqualTo(PUBLISHED);
        for (Seed untouched : List.of(second, third)) {
            assertThat(statusOf(untouched)).isEqualTo(PENDING);
            assertThat(retryCountOf(untouched)).isZero();
            assertThat(ADMIN.queryForObject("SELECT next_attempt_at IS NULL FROM outbox_events WHERE id = ?",
                    Boolean.class, untouched.id())).isTrue();
        }
    }

    // ---------- rollback and payload ----------

    @Test
    @DisplayName("a handler exception rolls the whole batch back and propagates")
    void aHandlerExceptionRollsBack() {
        Seed first = pending(1);
        Seed second = pending(2);
        AtomicInteger handled = new AtomicInteger();

        assertThatThrownBy(() -> repository(20).processBatch(row -> {
            if (handled.incrementAndGet() == 2) {
                throw new IllegalStateException("handler failed");
            }
            return Outcome.PUBLISHED;
        })).isInstanceOf(IllegalStateException.class).hasMessage("handler failed");

        for (Seed seed : List.of(first, second)) {
            assertThat(statusOf(seed)).isEqualTo(PENDING);
            assertThat(ADMIN.queryForObject("SELECT published_at IS NULL FROM outbox_events WHERE id = ?",
                    Boolean.class, seed.id())).isTrue();
        }
    }

    @Test
    @DisplayName("the payload reaches the handler as JSON equal to the stored one, compared as a tree")
    void thePayloadIsEqualAsAJsonTree() {
        String stored = "{\"b\": 1, \"a\": [1, 2, null], \"c\": {\"x\": \"y\", \"w\": 2.50}}";
        seed(PENDING, 0, 1, null, stored);
        List<String> received = new ArrayList<>();

        repository(20).processBatch(row -> {
            received.add(row.payloadJson());
            return Outcome.PUBLISHED;
        });

        assertThat(received).hasSize(1);
        assertThat(MAPPER.readTree(received.get(0))).isEqualTo(MAPPER.readTree(stored));
    }

    @Test
    @DisplayName("a claimed row's toString never prints the payload")
    void toStringNeverPrintsThePayload() {
        seed(PENDING, 0, 1, null, "{\"secret\": \"payload-text\"}");
        List<String> texts = new ArrayList<>();

        repository(20).processBatch(row -> {
            texts.add(row.toString());
            return Outcome.PUBLISHED;
        });

        assertThat(texts).hasSize(1);
        assertThat(texts.get(0)).doesNotContain("payload-text").doesNotContain("secret");
    }

    // ---------- concurrency ----------

    @Test
    @DisplayName("two threads on 20 rows, forced to overlap, handle no event twice and every row ends PUBLISHED")
    void twoThreadsNeverHandleTheSameRow() throws Exception {
        for (int i = 1; i <= TOTAL_ROWS; i++) {
            pending(i);
        }
        Map<UUID, AtomicInteger> handledCount = new ConcurrentHashMap<>();
        CountDownLatch bothInside = new CountDownLatch(2);
        Callable<BatchResult> worker = () -> {
            AtomicInteger own = new AtomicInteger();
            return repository(HALF_BATCH).processBatch(row -> {
                handledCount.computeIfAbsent(row.eventId(), key -> new AtomicInteger()).incrementAndGet();
                if (own.incrementAndGet() == 1) {
                    bothInside.countDown();
                    awaitQuietly(bothInside);
                }
                return Outcome.PUBLISHED;
            });
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<BatchResult> one = pool.submit(worker);
            Future<BatchResult> two = pool.submit(worker);
            BatchResult first = one.get(WAIT_SECONDS, TimeUnit.SECONDS);
            BatchResult second = two.get(WAIT_SECONDS, TimeUnit.SECONDS);

            assertThat(bothInside.getCount()).as("both transactions were inside the handler together").isZero();
            assertThat(first.claimed() + second.claimed()).isLessThanOrEqualTo(TOTAL_ROWS);
        } finally {
            pool.shutdownNow();
        }
        for (int batch = 0; batch < MAX_DRAIN_BATCHES; batch++) {
            int claimed = repository(HALF_BATCH).processBatch(row -> {
                handledCount.computeIfAbsent(row.eventId(), key -> new AtomicInteger()).incrementAndGet();
                return Outcome.PUBLISHED;
            }).claimed();
            if (claimed == 0) {
                break;
            }
        }

        Integer stillPending = ADMIN.queryForObject("SELECT count(*) FROM outbox_events WHERE status = 'PENDING'",
                Integer.class);
        assertThat(stillPending).as("PENDING rows left after at most " + MAX_DRAIN_BATCHES + " drain batches; "
                + "handled so far: " + handledCount.size()).isZero();
        assertThat(handledCount).hasSize(TOTAL_ROWS);
        assertThat(handledCount.values()).allSatisfy(count -> assertThat(count).hasValue(1));
        assertThat(ADMIN.queryForObject("SELECT count(*) FROM outbox_events WHERE status = 'PUBLISHED'",
                Integer.class)).isEqualTo(TOTAL_ROWS);
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(LATCH_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}