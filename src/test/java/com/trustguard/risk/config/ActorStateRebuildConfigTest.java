package com.trustguard.risk.config;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.SQLNonTransientConnectionException;
import java.util.List;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.CannotCreateTransactionException;

import com.trustguard.shared.error.ActorStateBuildException;
import com.trustguard.shared.error.ScoringTimeoutException;

import io.github.resilience4j.retry.Retry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B-013b Rulings 192, 199 and 210: the shape of the rebuild executor and what the retry does and does not retry. No
 * Spring context and no Docker. The classification of a REAL statement timeout is pinned in
 * ActorStateRebuildServiceIntegrationTest. The SQLSTATE list of Ruling 210 is UNVERIFIED against pgjdbc.
 */
class ActorStateRebuildConfigTest {

    private static final String SQLSTATE_QUERY_CANCELED = "57014";
    private static final String SQLSTATE_CONNECTION_FAILURE = "08006";
    private static final String SQLSTATE_AUTHENTICATION = "28P01";
    private static final String SQLSTATE_PROTOCOL_VIOLATION = "08P01";
    private static final List<String> TRANSIENT_SQLSTATES = List.of("08001", "08003", "08006", "57P01", "57P03");
    private static final int EXPECTED_POOL_SIZE = 8;
    private static final int EXPECTED_QUEUE = 8;

    @Test
    void the_executor_has_eight_threads_a_queue_of_eight_and_aborts_when_full() {
        ThreadPoolTaskExecutor executor = ActorStateRebuildConfig.newExecutor();
        executor.initialize();
        try {
            ThreadPoolExecutor pool = executor.getThreadPoolExecutor();

            assertThat(pool.getCorePoolSize()).isEqualTo(EXPECTED_POOL_SIZE);
            assertThat(pool.getMaximumPoolSize()).isEqualTo(EXPECTED_POOL_SIZE);
            assertThat(pool.getQueue().remainingCapacity()).isEqualTo(EXPECTED_QUEUE);
            assertThat(pool.allowsCoreThreadTimeOut()).isTrue();
            assertThat(pool.getRejectedExecutionHandler()).isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void a_statement_timeout_is_recognised_by_type_by_sqlstate_and_through_a_wrapper() {
        assertThat(ActorStateRebuildConfig.isStatementTimeout(new QueryTimeoutException("x"))).isTrue();
        assertThat(ActorStateRebuildConfig.isStatementTimeout(
                new DataAccessResourceFailureException("x", new SQLException("canceled", SQLSTATE_QUERY_CANCELED))))
                .isTrue();
        assertThat(ActorStateRebuildConfig.isStatementTimeout(new DataAccessResourceFailureException("x"))).isFalse();
    }

    @Test
    void a_spring_wrapper_alone_is_not_transient() {
        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(new CannotGetJdbcConnectionException("x")))
                .isFalse();
        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(new CannotCreateTransactionException("x")))
                .isFalse();
        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(new DataAccessResourceFailureException("x")))
                .isFalse();
    }

    @Test
    void a_wrapper_with_a_sql_transient_connection_cause_is_transient() {
        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(
                new CannotGetJdbcConnectionException("x", new SQLTransientConnectionException("pool timeout"))))
                .isTrue();
        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(
                new CannotCreateTransactionException("x", new SQLTransientConnectionException("pool timeout"))))
                .isTrue();
    }

    @Test
    void a_wrapper_with_the_sqlstate_08006_cause_is_transient() {
        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(new CannotGetJdbcConnectionException("x",
                new SQLException("down", SQLSTATE_CONNECTION_FAILURE)))).isTrue();
    }

    @Test
    void each_sqlstate_of_ruling_210_is_transient() {
        for (String state : TRANSIENT_SQLSTATES) {
            assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(
                    new DataAccessResourceFailureException("x", new SQLException("down", state)))).as(state).isTrue();
        }
    }

    @Test
    void an_authentication_failure_a_protocol_violation_and_a_non_transient_connection_failure_are_not_retried() {
        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(new CannotGetJdbcConnectionException("x",
                new SQLException("password", SQLSTATE_AUTHENTICATION)))).isFalse();
        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(new CannotGetJdbcConnectionException("x",
                new SQLException("protocol", SQLSTATE_PROTOCOL_VIOLATION)))).isFalse();
        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(new CannotGetJdbcConnectionException("x",
                new SQLNonTransientConnectionException("x")))).isFalse();
    }

    @Test
    void a_timeout_wrapped_as_a_connection_style_exception_is_not_transient() {
        Throwable wrapped = new DataAccessResourceFailureException("x",
                new SQLException("canceled", SQLSTATE_QUERY_CANCELED));

        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(wrapped)).isFalse();
        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(new QueryTimeoutException("x"))).isFalse();
        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(new ActorStateBuildException("x"))).isFalse();
        assertThat(ActorStateRebuildConfig.isTransientConnectionFailure(new ScoringTimeoutException("x"))).isFalse();
    }

    @Test
    void the_retry_makes_a_second_attempt_for_a_transient_failure_and_gives_up_after_two() {
        Retry retry = ActorStateRebuildConfig.newRetry();
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(() -> retry.executeSupplier(() -> {
            attempts.incrementAndGet();
            throw new CannotGetJdbcConnectionException("x", new SQLTransientConnectionException("pool timeout"));
        })).isInstanceOf(CannotGetJdbcConnectionException.class);

        assertThat(attempts).hasValue(2);
    }

    @Test
    void the_retry_does_not_repeat_a_timeout_a_damaged_row_a_spent_budget_or_a_bare_wrapper() {
        Retry retry = ActorStateRebuildConfig.newRetry();
        AtomicInteger attempts = new AtomicInteger();

        assertThatThrownBy(() -> retry.executeSupplier(() -> {
            attempts.incrementAndGet();
            throw new QueryTimeoutException("x");
        })).isInstanceOf(QueryTimeoutException.class);
        assertThatThrownBy(() -> retry.executeSupplier(() -> {
            attempts.incrementAndGet();
            throw new ActorStateBuildException("x");
        })).isInstanceOf(ActorStateBuildException.class);
        assertThatThrownBy(() -> retry.executeSupplier(() -> {
            attempts.incrementAndGet();
            throw new ScoringTimeoutException("x");
        })).isInstanceOf(ScoringTimeoutException.class);
        assertThatThrownBy(() -> retry.executeSupplier(() -> {
            attempts.incrementAndGet();
            throw new CannotGetJdbcConnectionException("x");
        })).isInstanceOf(CannotGetJdbcConnectionException.class);

        assertThat(attempts).hasValue(4);
    }
}