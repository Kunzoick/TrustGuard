package com.trustguard.ratelimit.velocity;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemoryVelocityCounterTest {

    private static final long SECOND = 1_000_000_000L;
    private static final long START = 1_000L * SECOND;
    private static final long SLOT_BASE = 1_000_003L;
    private static final int BUCKETS = InMemoryVelocityCounter.BUCKETS;
    private static final int AT_CAP_BATCH = InMemoryVelocityCounter.AT_CAP_BATCH;
    private static final int CLEANUP_EVERY = InMemoryVelocityCounter.CLEANUP_EVERY;
    private static final int WINDOW = 60;
    private static final int LONG_WINDOW = 3_600;
    private static final int SHORT_WINDOW = 1;
    private static final int BIG_CAP = 1_000;
    private static final int MAX_ID = 256;
    private static final int MAX_EVENT = 64;
    private static final int MAX_WINDOW = 86_400;
    private static final int WARN_PAUSE_SECONDS = 61;
    private static final int MAX_PASSES = 20;
    private static final String TENANT = "tenant-a";
    private static final String ACTOR = "actor-1";
    private static final String EVENT = "login-failed";
    private static final String MESSAGE_TENANT = "tenantId must not be blank and at most 256 characters.";
    private static final String MESSAGE_ACTOR = "actorId must not be blank and at most 256 characters.";
    private static final String MESSAGE_EVENT = "eventType must not be blank and at most 64 characters.";
    private static final String MESSAGE_WINDOW = "windowSeconds must be between 1 and 86400.";
    private static final String MESSAGE_DELTA = "delta must be between 1 and 2147483647.";

    private final AtomicLong clock = new AtomicLong(START);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private Logger counterLogger;

    @BeforeEach
    void attachAppender() {
        counterLogger = (Logger) LoggerFactory.getLogger(InMemoryVelocityCounter.class);
        appender.start();
        counterLogger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        counterLogger.detachAppender(appender);
        appender.stop();
    }

    // ---- helpers -------------------------------------------------------------------------------------------

    private InMemoryVelocityCounter newCounter(int maxKeys, int maxKeysPerTenant) {
        return new InMemoryVelocityCounter(maxKeys, maxKeysPerTenant, registry, clock::get);
    }

    private InMemoryVelocityCounter newCounter() {
        return newCounter(BIG_CAP, BIG_CAP);
    }

    private static long bucketNanos(int windowSeconds) {
        return windowSeconds * SECOND / BUCKETS;
    }

    private static int hit(InMemoryVelocityCounter counter) {
        return counter.increment(TENANT, ACTOR, EVENT, WINDOW);
    }

    private static int seen(InMemoryVelocityCounter counter) {
        return counter.count(TENANT, ACTOR, EVENT, WINDOW);
    }

    private double untracked(String reason) {
        return registry.get(InMemoryVelocityCounter.COUNTER_UNTRACKED)
                .tag(InMemoryVelocityCounter.TAG_REASON, reason)
                .counter()
                .count();
    }

    private List<ILoggingEvent> warnings() {
        return appender.list.stream().filter(event -> event.getLevel() == Level.WARN).toList();
    }

    private void cleanUntilEmpty(InMemoryVelocityCounter counter) {
        for (int pass = 0; pass < MAX_PASSES && counter.keyCount() > 0; pass++) {
            counter.cleanupPass(AT_CAP_BATCH);
        }
    }

    // ---- interface and basics --------------------------------------------------------------------------------

    @Test
    void interfaceHasExactlyTheTwoRuleMethods() {
        List<String> names = Arrays.stream(VelocityCounter.class.getDeclaredMethods())
                .map(Method::getName)
                .sorted()
                .toList();

        assertThat(names).isEqualTo(List.of("count", "increment"));
    }

    @Test
    void incrementReturnsTheRunningCount() {
        InMemoryVelocityCounter counter = newCounter();

        assertThat(hit(counter)).isEqualTo(1);
        assertThat(hit(counter)).isEqualTo(2);
        assertThat(hit(counter)).isEqualTo(3);
        assertThat(seen(counter)).isEqualTo(3);
    }

    @Test
    void countChangesNothing() {
        InMemoryVelocityCounter counter = newCounter();
        hit(counter);

        assertThat(seen(counter)).isEqualTo(1);
        assertThat(seen(counter)).isEqualTo(1);
        assertThat(hit(counter)).isEqualTo(2);
    }

    @Test
    void countOfAnUnknownKeyCreatesAndReservesNothing() {
        InMemoryVelocityCounter counter = newCounter(1, 1);
        hit(counter);

        assertThat(counter.count("other", ACTOR, EVENT, WINDOW)).isZero();

        assertThat(counter.keyCount()).isEqualTo(1);
        assertThat(counter.reservedKeys()).isEqualTo(1);
        assertThat(counter.tenantEntryCount()).isEqualTo(1);
        assertThat(untracked(InMemoryVelocityCounter.REASON_GLOBAL)).isZero();
    }

    // ---- window precision (Ruling 216, floor) ----------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(ints = {1, 7, 10, 3_600})
    void eventCountsUntilItsSixtyBucketsAreOverAndNeverAtTheWindow(int window) {
        InMemoryVelocityCounter counter = newCounter();
        long bucket = bucketNanos(window);
        long windowNanos = window * SECOND;
        long start = bucket * SLOT_BASE;

        clock.set(start);
        assertThat(counter.increment(TENANT, ACTOR, EVENT, window)).isEqualTo(1);
        clock.set(start + windowNanos - bucket + 1);
        assertThat(counter.count(TENANT, ACTOR, EVENT, window)).isEqualTo(1);
        clock.set(start + BUCKETS * bucket - 1);
        assertThat(counter.count(TENANT, ACTOR, EVENT, window)).isEqualTo(1);
        clock.set(start + BUCKETS * bucket);
        assertThat(counter.count(TENANT, ACTOR, EVENT, window)).isZero();
        clock.set(start + windowNanos);
        assertThat(counter.count(TENANT, ACTOR, EVENT, window)).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 7, 10, 3_600})
    void eventIsDroppedLessThanOneBucketPlusSixtyNanosEarly(int window) {
        InMemoryVelocityCounter counter = newCounter();
        long bucket = bucketNanos(window);
        long windowNanos = window * SECOND;
        long start = bucket * SLOT_BASE;
        long eventTime = start + bucket - 1;
        long firstUncounted = start + BUCKETS * bucket;

        clock.set(eventTime);
        assertThat(counter.increment(TENANT, ACTOR, EVENT, window)).isEqualTo(1);
        clock.set(firstUncounted - 1);
        assertThat(counter.count(TENANT, ACTOR, EVENT, window)).isEqualTo(1);
        clock.set(firstUncounted);
        assertThat(counter.count(TENANT, ACTOR, EVENT, window)).isZero();

        long early = windowNanos - (firstUncounted - eventTime);
        assertThat(early).isNotNegative();
        assertThat(early).isLessThan(bucket + BUCKETS);
    }

    @Test
    void ringPositionIsReusedAfterSixtyBuckets() {
        InMemoryVelocityCounter counter = newCounter();

        assertThat(hit(counter)).isEqualTo(1);
        clock.addAndGet(BUCKETS * bucketNanos(WINDOW));
        assertThat(hit(counter)).isEqualTo(1);
        assertThat(seen(counter)).isEqualTo(1);
    }

    @Test
    void bucketsAreAddedUpAndDropOutOneByOne() {
        InMemoryVelocityCounter counter = newCounter();
        long bucket = bucketNanos(WINDOW);
        long start = bucket * SLOT_BASE;

        clock.set(start);
        assertThat(hit(counter)).isEqualTo(1);
        clock.set(start + bucket);
        assertThat(hit(counter)).isEqualTo(2);
        clock.set(start + 2 * bucket);
        assertThat(hit(counter)).isEqualTo(3);

        clock.set(start + (BUCKETS - 1) * bucket);
        assertThat(seen(counter)).isEqualTo(3);
        clock.set(start + BUCKETS * bucket);
        assertThat(seen(counter)).isEqualTo(2);
        clock.set(start + (BUCKETS + 1) * bucket);
        assertThat(seen(counter)).isEqualTo(1);
        clock.set(start + (BUCKETS + 2) * bucket);
        assertThat(seen(counter)).isZero();
    }

    @Test
    void anOlderSlotNeitherOverwritesTheRingNorAddsItsEvent() {
        InMemoryVelocityCounter counter = newCounter();
        long bucket = bucketNanos(WINDOW);
        long start = bucket * SLOT_BASE;

        clock.set(start + BUCKETS * bucket);
        assertThat(hit(counter)).isEqualTo(1);

        clock.set(start);
        assertThat(hit(counter)).isZero();

        clock.set(start + BUCKETS * bucket);
        assertThat(seen(counter)).isEqualTo(1);
    }

    @Test
    void negativeNanoTimeWorks() {
        InMemoryVelocityCounter counter = newCounter();

        clock.set(-5 * SECOND);
        assertThat(hit(counter)).isEqualTo(1);
        clock.set(-4 * SECOND);
        assertThat(hit(counter)).isEqualTo(2);

        clock.set(54 * SECOND);
        assertThat(seen(counter)).isEqualTo(2);
        clock.set(55 * SECOND);
        assertThat(seen(counter)).isEqualTo(1);
        clock.set(56 * SECOND);
        assertThat(seen(counter)).isZero();
    }

    @Test
    void timeAroundZeroWorks() {
        InMemoryVelocityCounter counter = newCounter();

        clock.set(-1L);
        assertThat(hit(counter)).isEqualTo(1);
        clock.set(0L);
        assertThat(hit(counter)).isEqualTo(2);

        clock.set(59 * SECOND);
        assertThat(seen(counter)).isEqualTo(1);
        clock.set(60 * SECOND);
        assertThat(seen(counter)).isZero();
    }

    // ---- saturation (Ruling 232) -----------------------------------------------------------------------------

    @Test
    void aBucketAndTheResultSaturateAtIntegerMax() {
        InMemoryVelocityCounter counter = newCounter();

        for (int i = 0; i < 5; i++) {
            assertThat(counter.incrementBy(TENANT, ACTOR, EVENT, WINDOW, Integer.MAX_VALUE))
                    .isEqualTo(Integer.MAX_VALUE);
        }
        assertThat(seen(counter)).isEqualTo(Integer.MAX_VALUE);
        assertThat(hit(counter)).isEqualTo(Integer.MAX_VALUE);
    }

    @Test
    void theSumOfSeveralFullBucketsSaturatesAndIsNeverNegative() {
        InMemoryVelocityCounter counter = newCounter();
        long bucket = bucketNanos(WINDOW);
        long start = bucket * SLOT_BASE;

        for (int i = 0; i < 3; i++) {
            clock.set(start + i * bucket);
            assertThat(counter.incrementBy(TENANT, ACTOR, EVENT, WINDOW, Integer.MAX_VALUE))
                    .isEqualTo(Integer.MAX_VALUE);
        }
        assertThat(seen(counter)).isEqualTo(Integer.MAX_VALUE);
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L, 2_147_483_648L, Long.MIN_VALUE, Long.MAX_VALUE})
    void aDeltaOutsideOneToIntegerMaxIsRejected(long delta) {
        InMemoryVelocityCounter counter = newCounter();

        assertThatThrownBy(() -> counter.incrementBy(TENANT, ACTOR, EVENT, WINDOW, delta))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(MESSAGE_DELTA);
        assertThat(counter.keyCount()).isZero();
    }

    // ---- isolation and key identity (Ruling 218) -------------------------------------------------------------

    @Test
    void tenantsActorsEventTypesAndWindowsAreSeparateKeys() {
        InMemoryVelocityCounter counter = newCounter();

        assertThat(counter.increment("t1", "a", "e", WINDOW)).isEqualTo(1);
        assertThat(counter.increment("t1", "a", "e", WINDOW)).isEqualTo(2);
        assertThat(counter.increment("t2", "a", "e", WINDOW)).isEqualTo(1);
        assertThat(counter.increment("t1", "b", "e", WINDOW)).isEqualTo(1);
        assertThat(counter.increment("t1", "a", "f", WINDOW)).isEqualTo(1);
        assertThat(counter.increment("t1", "a", "e", WINDOW * 2)).isEqualTo(1);

        assertThat(counter.count("t1", "a", "e", WINDOW)).isEqualTo(2);
        assertThat(counter.keyCount()).isEqualTo(5);
    }

    @Test
    void keysThatWouldCollideWhenJoinedAreSeparate() {
        InMemoryVelocityCounter counter = newCounter();

        assertThat(counter.increment("a", "b:c", EVENT, WINDOW)).isEqualTo(1);
        assertThat(counter.increment("a:b", "c", EVENT, WINDOW)).isEqualTo(1);
        assertThat(counter.increment("a", "b|c", EVENT, WINDOW)).isEqualTo(1);
        assertThat(counter.increment("a|b", "c", EVENT, WINDOW)).isEqualTo(1);

        assertThat(counter.keyCount()).isEqualTo(4);
    }

    // ---- input validation (Ruling 215) -----------------------------------------------------------------------

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void aBlankTenantIsRejected(String tenant) {
        InMemoryVelocityCounter counter = newCounter();

        assertThatThrownBy(() -> counter.increment(tenant, ACTOR, EVENT, WINDOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(MESSAGE_TENANT);
        assertThatThrownBy(() -> counter.count(tenant, ACTOR, EVENT, WINDOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(MESSAGE_TENANT);
        assertThat(counter.keyCount()).isZero();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void aBlankActorIsRejected(String actor) {
        InMemoryVelocityCounter counter = newCounter();

        assertThatThrownBy(() -> counter.increment(TENANT, actor, EVENT, WINDOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(MESSAGE_ACTOR);
        assertThatThrownBy(() -> counter.count(TENANT, actor, EVENT, WINDOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(MESSAGE_ACTOR);
        assertThat(counter.keyCount()).isZero();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t"})
    void aBlankEventTypeIsRejected(String eventType) {
        InMemoryVelocityCounter counter = newCounter();

        assertThatThrownBy(() -> counter.increment(TENANT, ACTOR, eventType, WINDOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(MESSAGE_EVENT);
        assertThatThrownBy(() -> counter.count(TENANT, ACTOR, eventType, WINDOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(MESSAGE_EVENT);
        assertThat(counter.keyCount()).isZero();
    }

    @Test
    void lengthLimitsAreEnforcedAndTheMessageNeverEchoesTheValue() {
        InMemoryVelocityCounter counter = newCounter();
        String tooLongId = "x".repeat(MAX_ID + 1);
        String tooLongEvent = "e".repeat(MAX_EVENT + 1);

        assertThatThrownBy(() -> counter.increment(tooLongId, ACTOR, EVENT, WINDOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(MESSAGE_TENANT);
        assertThatThrownBy(() -> counter.increment(TENANT, tooLongId, EVENT, WINDOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(MESSAGE_ACTOR);
        assertThatThrownBy(() -> counter.increment(TENANT, ACTOR, tooLongEvent, WINDOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(MESSAGE_EVENT);

        assertThat(counter.increment("x".repeat(MAX_ID), "y".repeat(MAX_ID), "e".repeat(MAX_EVENT), WINDOW))
                .isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, MAX_WINDOW + 1, Integer.MIN_VALUE, Integer.MAX_VALUE})
    void aWindowOutsideTheRangeIsRejected(int window) {
        InMemoryVelocityCounter counter = newCounter();

        assertThatThrownBy(() -> counter.increment(TENANT, ACTOR, EVENT, window))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(MESSAGE_WINDOW);
        assertThatThrownBy(() -> counter.count(TENANT, ACTOR, EVENT, window))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(MESSAGE_WINDOW);
        assertThat(counter.keyCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, MAX_WINDOW})
    void theWindowBoundsThemselvesAreAccepted(int window) {
        InMemoryVelocityCounter counter = newCounter();

        assertThat(counter.increment(TENANT, ACTOR, EVENT, window)).isEqualTo(1);
    }

    // ---- constructor limits (Ruling 237) ---------------------------------------------------------------------

    @Test
    void theConstructorRejectsBadLimitsAndAcceptsTheUpperBound() {
        assertThatThrownBy(() -> newCounter(0, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> newCounter(1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> newCounter(1, 2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> newCounter(InMemoryVelocityCounter.MAX_KEYS_LIMIT + 1, 1))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(newCounter(InMemoryVelocityCounter.MAX_KEYS_LIMIT, 1).keyCount()).isZero();
    }

    // ---- the global limit (Rulings 219, 224, 226) ------------------------------------------------------------

    @Test
    void theGlobalLimitRefusesNewKeysCountsThemAndWarnsOncePerMinute() {
        InMemoryVelocityCounter counter = newCounter(2, 2);

        assertThat(counter.increment("t1", ACTOR, EVENT, LONG_WINDOW)).isEqualTo(1);
        assertThat(counter.increment("t2", ACTOR, EVENT, LONG_WINDOW)).isEqualTo(1);
        assertThat(counter.increment("t3", ACTOR, EVENT, LONG_WINDOW)).isZero();
        assertThat(counter.increment("t4", ACTOR, EVENT, LONG_WINDOW)).isZero();

        assertThat(untracked(InMemoryVelocityCounter.REASON_GLOBAL)).isEqualTo(2.0);
        assertThat(untracked(InMemoryVelocityCounter.REASON_TENANT)).isZero();
        assertThat(counter.keyCount()).isEqualTo(2);
        assertThat(counter.reservedKeys()).isEqualTo(2);
        assertThat(counter.count("t3", ACTOR, EVENT, LONG_WINDOW)).isZero();
        assertThat(warnings()).hasSize(1);

        clock.addAndGet(WARN_PAUSE_SECONDS * SECOND);
        assertThat(counter.increment("t5", ACTOR, EVENT, LONG_WINDOW)).isZero();
        assertThat(warnings()).hasSize(2);
    }

    @Test
    void theWarningTextIsFixedAndCarriesNoIdentifier() {
        InMemoryVelocityCounter counter = newCounter(1, 1);
        counter.increment("t1", ACTOR, EVENT, LONG_WINDOW);

        counter.increment("secret-tenant", "secret-actor", EVENT, LONG_WINDOW);

        assertThat(warnings()).hasSize(1);
        assertThat(warnings().get(0).getFormattedMessage()).isEqualTo(InMemoryVelocityCounter.LOG_AT_CAP);
        assertThat(warnings().get(0).getFormattedMessage()).doesNotContain("secret");
    }

    @Test
    void anExistingKeyKeepsCountingAtTheGlobalLimit() {
        InMemoryVelocityCounter counter = newCounter(1, 1);

        assertThat(hit(counter)).isEqualTo(1);
        assertThat(hit(counter)).isEqualTo(2);
        assertThat(hit(counter)).isEqualTo(3);
        assertThat(untracked(InMemoryVelocityCounter.REASON_GLOBAL)).isZero();
    }

    @Test
    void whenBothLimitsWouldRefuseTheReasonIsGlobal() {
        InMemoryVelocityCounter counter = newCounter(2, 2);
        counter.increment("A", "1", EVENT, LONG_WINDOW);
        counter.increment("A", "2", EVENT, LONG_WINDOW);

        assertThat(counter.increment("A", "3", EVENT, LONG_WINDOW)).isZero();

        assertThat(untracked(InMemoryVelocityCounter.REASON_GLOBAL)).isEqualTo(1.0);
        assertThat(untracked(InMemoryVelocityCounter.REASON_TENANT)).isZero();
        assertThat(counter.tenantKeyCount("A")).isEqualTo(2);
        assertThat(counter.reservedKeys()).isEqualTo(2);
        assertThat(warnings()).hasSize(1);
    }

    @Test
    void aFreshKeyIsAdmittedAtTheGlobalLimitWhenIdleKeysCanBeReclaimed() {
        InMemoryVelocityCounter counter = newCounter(2, 2);
        counter.increment("t1", ACTOR, EVENT, SHORT_WINDOW);
        counter.increment("t2", ACTOR, EVENT, SHORT_WINDOW);
        clock.addAndGet(2 * SECOND);

        assertThat(counter.increment("t3", ACTOR, EVENT, LONG_WINDOW)).isEqualTo(1);

        assertThat(counter.keyCount()).isEqualTo(1);
        assertThat(counter.reservedKeys()).isEqualTo(1);
        assertThat(untracked(InMemoryVelocityCounter.REASON_GLOBAL)).isZero();
    }

    // ---- the per-tenant quota (Rulings 224, 230, 231) --------------------------------------------------------

    @Test
    void theTenantQuotaRefusesOnlyThatTenantAndCountsItWithoutAWarning() {
        InMemoryVelocityCounter counter = newCounter(100, 2);

        assertThat(counter.increment("A", "a1", EVENT, LONG_WINDOW)).isEqualTo(1);
        assertThat(counter.increment("A", "a2", EVENT, LONG_WINDOW)).isEqualTo(1);
        assertThat(counter.increment("A", "a3", EVENT, LONG_WINDOW)).isZero();
        assertThat(counter.increment("A", "a1", EVENT, LONG_WINDOW)).isEqualTo(2);
        assertThat(counter.increment("B", "b1", EVENT, LONG_WINDOW)).isEqualTo(1);

        assertThat(untracked(InMemoryVelocityCounter.REASON_TENANT)).isEqualTo(1.0);
        assertThat(untracked(InMemoryVelocityCounter.REASON_GLOBAL)).isZero();
        assertThat(counter.tenantKeyCount("A")).isEqualTo(2);
        assertThat(counter.tenantKeyCount("B")).isEqualTo(1);
        assertThat(counter.tenantEntryCount()).isEqualTo(2);
        assertThat(counter.reservedKeys()).isEqualTo(3);
        assertThat(warnings()).isEmpty();
    }

    @Test
    void anIdleQuotaIsReclaimedBeforeAnyPeriodicPassAndOtherTenantsAreUntouched() {
        InMemoryVelocityCounter counter = newCounter(10, 2);
        counter.increment("A", "a1", EVENT, SHORT_WINDOW);
        counter.increment("A", "a2", EVENT, SHORT_WINDOW);
        counter.increment("B", "b1", EVENT, LONG_WINDOW);
        clock.addAndGet(2 * SECOND);

        assertThat(counter.increment("A", "a3", EVENT, LONG_WINDOW)).isEqualTo(1);

        assertThat(counter.count("B", "b1", EVENT, LONG_WINDOW)).isEqualTo(1);
        assertThat(counter.tenantKeyCount("A")).isEqualTo(1);
        assertThat(counter.keyCount()).isEqualTo(2);
        assertThat(untracked(InMemoryVelocityCounter.REASON_TENANT)).isZero();
    }

    @Test
    void theAtLimitPassRunsAtMostOncePerSecond() {
        InMemoryVelocityCounter counter = newCounter(10, 2);
        counter.increment("A", "a1", EVENT, SHORT_WINDOW);
        counter.increment("A", "a2", EVENT, SHORT_WINDOW);

        clock.addAndGet(SECOND / 2);
        assertThat(counter.increment("A", "a3", EVENT, LONG_WINDOW)).isZero();

        clock.addAndGet(SECOND * 7 / 10);
        assertThat(counter.increment("A", "a3", EVENT, LONG_WINDOW)).isZero();
        assertThat(counter.keyCount()).isEqualTo(2);

        clock.addAndGet(SECOND * 4 / 10);
        assertThat(counter.increment("A", "a3", EVENT, LONG_WINDOW)).isEqualTo(1);
        assertThat(counter.keyCount()).isEqualTo(1);
        assertThat(counter.reservedKeys()).isEqualTo(1);
        assertThat(counter.tenantKeyCount("A")).isEqualTo(1);
    }

    // ---- cleanup (Rulings 219, 229) ---------------------------------------------------------------------------

    @Test
    void cleanupRemovesIdleKeysAndKeepsLiveOnes() {
        InMemoryVelocityCounter counter = newCounter();
        counter.increment("idle", ACTOR, EVENT, SHORT_WINDOW);
        counter.increment("live", ACTOR, EVENT, LONG_WINDOW);
        clock.addAndGet(2 * SECOND);

        counter.cleanupPass(CLEANUP_EVERY);

        assertThat(counter.keyCount()).isEqualTo(1);
        assertThat(counter.reservedKeys()).isEqualTo(1);
        assertThat(counter.tenantEntryCount()).isEqualTo(1);
        assertThat(counter.count("live", ACTOR, EVENT, LONG_WINDOW)).isEqualTo(1);
        assertThat(counter.increment("idle", ACTOR, EVENT, SHORT_WINDOW)).isEqualTo(1);
    }

    @Test
    void cleanupGivesBackExactlyOneTenantSlotPerRemovedKey() {
        InMemoryVelocityCounter counter = newCounter(100, 3);
        counter.increment("A", "a1", EVENT, SHORT_WINDOW);
        counter.increment("A", "a2", EVENT, SHORT_WINDOW);
        counter.increment("A", "a3", EVENT, LONG_WINDOW);
        clock.addAndGet(2 * SECOND);

        counter.cleanupPass(CLEANUP_EVERY);

        assertThat(counter.keyCount()).isEqualTo(1);
        assertThat(counter.reservedKeys()).isEqualTo(1);
        assertThat(counter.tenantKeyCount("A")).isEqualTo(1);
        assertThat(counter.increment("A", "a4", EVENT, LONG_WINDOW)).isEqualTo(1);
        assertThat(counter.increment("A", "a5", EVENT, LONG_WINDOW)).isEqualTo(1);
        assertThat(counter.increment("A", "a6", EVENT, LONG_WINDOW)).isZero();
    }

    @Test
    void aFreshCounterIsNeverRemovedBeforeItsFirstEvent() {
        InMemoryVelocityCounter counter = newCounter();

        assertThat(hit(counter)).isEqualTo(1);
        counter.cleanupPass(AT_CAP_BATCH);

        assertThat(counter.keyCount()).isEqualTo(1);
        assertThat(seen(counter)).isEqualTo(1);
    }

    @Test
    void everyTwoHundredFiftySixthIncrementRunsACleanupPass() {
        InMemoryVelocityCounter counter = newCounter();
        for (int i = 0; i < 10; i++) {
            counter.increment("idle-" + i, ACTOR, EVENT, SHORT_WINDOW);
        }
        clock.addAndGet(2 * SECOND);

        for (int i = 0; i < CLEANUP_EVERY - 10 - 1; i++) {
            counter.increment("live", ACTOR, EVENT, LONG_WINDOW);
        }
        assertThat(counter.keyCount()).isEqualTo(11);

        counter.increment("live", ACTOR, EVENT, LONG_WINDOW);

        assertThat(counter.keyCount()).isEqualTo(1);
        assertThat(counter.reservedKeys()).isEqualTo(1);
    }

    // ---- no drift (Rulings 224, 230) -------------------------------------------------------------------------

    @Test
    void quotasNeverDriftAndEverythingReturnsToZero() {
        int tenants = 20;
        int actors = 15;
        InMemoryVelocityCounter counter = newCounter(50, 10);

        for (int t = 0; t < tenants; t++) {
            for (int a = 0; a < actors; a++) {
                counter.increment("tenant-" + t, "actor-" + a, EVENT, SHORT_WINDOW);
            }
        }

        int perTenantTotal = 0;
        for (int t = 0; t < tenants; t++) {
            int used = counter.tenantKeyCount("tenant-" + t);
            assertThat(used).isLessThanOrEqualTo(10);
            perTenantTotal += used;
        }
        assertThat(counter.keyCount()).isLessThanOrEqualTo(50);
        assertThat(counter.reservedKeys()).isEqualTo(counter.keyCount());
        assertThat(perTenantTotal).isEqualTo(counter.keyCount());
        assertThat(counter.tenantEntryCount()).isLessThanOrEqualTo(counter.keyCount());
        int refused = (int) untracked(InMemoryVelocityCounter.REASON_TENANT)
                + (int) untracked(InMemoryVelocityCounter.REASON_GLOBAL);
        assertThat(counter.keyCount() + refused).isEqualTo(tenants * actors);

        clock.addAndGet(2 * SECOND);
        cleanUntilEmpty(counter);

        assertThat(counter.keyCount()).isZero();
        assertThat(counter.reservedKeys()).isZero();
        assertThat(counter.tenantEntryCount()).isZero();
    }

    @Test
    void tenantChurnLeavesNoTenantEntryBehind() {
        int tenants = 1_000;
        InMemoryVelocityCounter counter = newCounter(5_000, 5_000);
        for (int t = 0; t < tenants; t++) {
            counter.increment("tenant-" + t, ACTOR, EVENT, SHORT_WINDOW);
        }
        assertThat(counter.tenantEntryCount()).isEqualTo(tenants);

        clock.addAndGet(2 * SECOND);
        cleanUntilEmpty(counter);

        assertThat(counter.tenantEntryCount()).isZero();
        assertThat(counter.keyCount()).isZero();
        assertThat(counter.reservedKeys()).isZero();
    }

    // ---- metrics ---------------------------------------------------------------------------------------------

    @Test
    void theGaugeReportsTheNumberOfKeys() {
        InMemoryVelocityCounter counter = newCounter();
        counter.increment("t1", ACTOR, EVENT, WINDOW);
        counter.increment("t2", ACTOR, EVENT, WINDOW);
        counter.increment("t3", ACTOR, EVENT, WINDOW);

        assertThat(registry.get(InMemoryVelocityCounter.GAUGE_KEYS).gauge().value()).isEqualTo(3.0);
    }
}