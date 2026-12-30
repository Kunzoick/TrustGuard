package com.trustguard.risk;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.trustguard.risk.config.ActorStateRebuildConfig;
import com.trustguard.risk.domain.ActorState;
import com.trustguard.risk.service.ActorStateRebuildService;
import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.error.TenantContextMissingException;
import com.trustguard.tenant.context.TenantContextHolder;
import com.zaxxer.hikari.HikariDataSource;

import io.github.resilience4j.retry.Retry;
import org.springframework.dao.InvalidDataAccessApiUsageException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B-013b AC 8 and Rulings 194, 199, 201, 209: the rebuild service is called through the REAL Spring proxy, so these
 * tests prove that the transaction opens, that TenantRlsAspect fires (rows of the tenant become visible only because
 * the aspect set app.tenant_id), that a real statement timeout is classified correctly and not retried, and that the
 * Spring data source really carries the Rule 8.8 pool values (runtime binding, not only the yml text).
 */
class ActorStateRebuildServiceIntegrationTest extends RiskIntegrationTestBase {

    private static final Duration GENEROUS = Duration.ofSeconds(5);
    private static final Duration SHORT = Duration.ofMillis(300);
    private static final long MIN_TIMEOUT_ELAPSED_MILLIS = 150;
    private static final long MAX_TIMEOUT_ELAPSED_MILLIS = 5_000;

    @Autowired
    private ActorStateRebuildService service;

    private static ActorId newActor() {
        return new ActorId("actor-" + UUID.randomUUID());
    }

    private static long deadlineIn(Duration duration) {
        return System.nanoTime() + duration.toNanos();
    }

    @Test
    void the_proxy_opens_the_transaction_and_the_aspect_makes_the_row_of_the_tenant_visible() {
        Seeded owner = seed();
        ActorId actor = newActor();
        ActorState state = ActorStateSamples.sample(4);
        insertRow(owner.tenantId(), actor, state);
        TenantContextHolder.set(contextOf(owner));

        Optional<ActorState> read = service.read(owner.tenantId(), actor, deadlineIn(GENEROUS));

        assertThat(read).contains(state);
    }

    @Test
    void a_call_without_a_tenant_context_fails_in_the_aspect() {
        Seeded owner = seed();

        assertThatThrownBy(() -> service.read(owner.tenantId(), newActor(), deadlineIn(GENEROUS)))
                .isInstanceOf(TenantContextMissingException.class);
    }

    @Test
    void a_context_of_another_tenant_never_reads_the_row_of_the_requested_tenant() {
        Seeded tenantA = seed();
        Seeded tenantB = seed();
        ActorId actor = newActor();
        insertRow(tenantA.tenantId(), actor, ActorStateSamples.sample(0));
        TenantContextHolder.set(contextOf(tenantB));

        assertThatThrownBy(() -> service.read(tenantA.tenantId(), actor, deadlineIn(GENEROUS)))
                .isInstanceOf(InvalidDataAccessApiUsageException.class)
                .hasRootCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    void the_context_of_tenant_b_does_not_see_a_row_of_tenant_a_with_the_same_actor_id() {
        Seeded tenantA = seed();
        Seeded tenantB = seed();
        ActorId actor = newActor();
        insertRow(tenantA.tenantId(), actor, ActorStateSamples.sample(0));
        TenantContextHolder.set(contextOf(tenantB));

        assertThat(service.read(tenantB.tenantId(), actor, deadlineIn(GENEROUS))).isEmpty();
    }

    @Test
    void a_deadline_that_has_passed_fails_before_any_statement_runs() {
        Seeded owner = seed();
        TenantContextHolder.set(contextOf(owner));

        assertThatThrownBy(() -> service.read(owner.tenantId(), newActor(), System.nanoTime() - 1))
                .isInstanceOf(com.trustguard.shared.error.ScoringTimeoutException.class);
    }

    @Test
    void a_real_statement_timeout_is_classified_as_a_timeout_is_not_retried_and_leaves_the_pool_usable()
            throws SQLException {
        Seeded owner = seed();
        ActorId actor = newActor();
        ActorState state = ActorStateSamples.sample(0);
        insertRow(owner.tenantId(), actor, state);
        TenantContextHolder.set(contextOf(owner));
        Retry retry = ActorStateRebuildConfig.newRetry();
        AtomicInteger attempts = new AtomicInteger();
        long[] elapsedMillis = new long[1];

        Throwable failure = null;
        try (Connection locker = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())) {
            locker.setAutoCommit(false);
            try (Statement lock = locker.createStatement()) {
                lock.execute("LOCK TABLE actor_state IN ACCESS EXCLUSIVE MODE");
            }
            long started = System.nanoTime();
            try {
                retry.executeSupplier(() -> {
                    attempts.incrementAndGet();
                    return service.read(owner.tenantId(), actor, deadlineIn(SHORT));
                });
            } catch (RuntimeException ex) {
                failure = ex;
            } finally {
                elapsedMillis[0] = (System.nanoTime() - started) / 1_000_000;
                locker.rollback();
            }
        }

        assertThat(failure).as("the read must fail while the table is locked").isNotNull();
        assertThat(ActorStateRebuildConfig.isStatementTimeout(failure)).as(String.valueOf(failure)).isTrue();
        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(failure)).as(String.valueOf(failure))
                .isFalse();
        assertThat(attempts).as("a statement timeout is never retried").hasValue(1);
        assertThat(elapsedMillis[0]).isBetween(MIN_TIMEOUT_ELAPSED_MILLIS, MAX_TIMEOUT_ELAPSED_MILLIS);
        assertThat(service.read(owner.tenantId(), actor, deadlineIn(GENEROUS))).contains(state);
    }

    @Test
    void the_spring_data_source_is_a_hikari_pool_with_the_rule_8_8_values() throws SQLException {
        HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);

        assertThat(hikari.getMaximumPoolSize()).isEqualTo(20);
        assertThat(hikari.getMinimumIdle()).isEqualTo(5);
        assertThat(hikari.getConnectionTimeout()).isEqualTo(3_000L);
        assertThat(hikari.getIdleTimeout()).isEqualTo(600_000L);
        assertThat(hikari.getMaxLifetime()).isEqualTo(1_800_000L);
        assertThat(hikari.getLeakDetectionThreshold()).isEqualTo(5_000L);
    }
}