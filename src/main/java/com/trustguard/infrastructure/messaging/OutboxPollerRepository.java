package com.trustguard.infrastructure.messaging;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import com.trustguard.shared.error.EventPersistenceException;

import lombok.Builder;

/**
 * The database side of the outbox poller (Rule 3.3, Rulings 127, 135 to 139, 141 and 152). It is the only class
 * that uses the platform data source, and it reads and updates outbox_events of all tenants as the role
 * trustguard_platform with explicit SQL.
 *
 * <p>{@link #processBatch} runs one transaction on the platform pool. It claims due PENDING rows, oldest first,
 * with FOR UPDATE SKIP LOCKED, so two pollers never claim the same row. For every row the handler decides:
 * PUBLISHED marks the row published; RETRY counts one failed attempt (Ruling 135); BROKER_UNAVAILABLE stops the
 * batch, commits what is done and leaves the current and the later rows untouched. The nth failed attempt
 * schedules the next one for base * 2^(n-1) later through next_attempt_at (Ruling 136), computed by
 * {@link OutboxProperties#delayAfterFailure(int)}; the attempt that reaches the configured maximum makes the row
 * FAILED. Times written use clock_timestamp(), because the transaction stays open while the handler waits on the
 * broker and now() would be the transaction start (Ruling 141). A handler RuntimeException rolls the whole batch
 * back and propagates, so rows may be published twice; consumers dedupe on eventId.
 *
 * <p>Known limit, owned by B-011b: the claim holds row locks and a pool connection while the handler publishes.
 * The broker call needs the 5 second timeout of Rule 9.8 and a batch deadline.
 *
 * <p>It builds its own JdbcTemplate, TransactionTemplate and DataSourceTransactionManager and registers none of
 * them (Rulings 103 and 138). It imports nothing from signals (Rule 2.2) and logs nothing about rows (Rule 14.7).
 */
@Repository
public class OutboxPollerRepository {

    private static final String STATUS_PENDING = "PENDING";
    private static final String STATUS_PUBLISHED = "PUBLISHED";
    private static final String STATUS_FAILED = "FAILED";

    private static final String CLAIM_SQL = "SELECT id, tenant_id, event_id, CAST(payload AS text) AS payload_text, "
            + "retry_count FROM outbox_events WHERE status = '" + STATUS_PENDING + "' "
            + "AND (next_attempt_at IS NULL OR next_attempt_at <= now()) "
            + "ORDER BY created_at, id LIMIT ? FOR UPDATE SKIP LOCKED";
    private static final String PUBLISH_SQL = "UPDATE outbox_events SET status = '" + STATUS_PUBLISHED + "', "
            + "published_at = clock_timestamp() WHERE id = ?";
    private static final String RETRY_SQL = "UPDATE outbox_events SET retry_count = ?, "
            + "next_attempt_at = clock_timestamp() + make_interval(secs => ?) WHERE id = ?";
    private static final String FAIL_SQL = "UPDATE outbox_events SET status = '" + STATUS_FAILED + "', "
            + "retry_count = ? WHERE id = ?";

    private static final int ROWS_PER_UPDATE = 1;
    private static final double MILLIS_PER_SECOND = 1000.0;
    private static final String MESSAGE_NO_OUTCOME = "The row handler returned no outcome.";
    private static final String MESSAGE_NO_RESULT = "The outbox batch produced no result.";
    private static final String MESSAGE_NOT_UPDATED = "The outbox row was not updated.";

    private static final RowMapper<OutboxRow> ROW_MAPPER = (rs, rowNum) -> new OutboxRow(
            rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class),
            rs.getObject("event_id", UUID.class), rs.getString("payload_text"), rs.getInt("retry_count"));

    /** What the handler decides for one claimed row. */
    public enum Outcome {
        /** The broker confirmed the message. */
        PUBLISHED,
        /** One failed attempt: a NACK, an unroutable return or a confirm timeout. */
        RETRY,
        /** The broker cannot be reached: stop the batch and change nothing for the rest. */
        BROKER_UNAVAILABLE
    }

    /** Decides what happens to one claimed row, normally by publishing it. */
    @FunctionalInterface
    public interface RowHandler {
        /**
         * Handles one claimed row.
         *
         * @param row the claimed row
         * @return the outcome; never null
         */
        Outcome handle(OutboxRow row);
    }

    /**
     * One claimed outbox row. toString never prints the payload (Rule 14.7).
     *
     * @param id          the outbox row id
     * @param tenantId    the tenant of the event
     * @param eventId     the event id
     * @param payloadJson the claim check message as PostgreSQL renders the JSONB (Ruling 137)
     * @param retryCount  failed attempts so far
     */
    public record OutboxRow(UUID id, UUID tenantId, UUID eventId, String payloadJson, int retryCount) {
        @Override
        public String toString() {
            return "OutboxRow[id=" + id + ", tenantId=" + tenantId + ", eventId=" + eventId
                    + ", retryCount=" + retryCount + "]";
        }
    }

    /**
     * A row that became FAILED in this batch: ids only, never the payload.
     *
     * @param tenantId the tenant of the event
     * @param eventId  the event id
     */
    public record FailedRow(UUID tenantId, UUID eventId) {
    }

    /**
     * What one batch did.
     *
     * @param claimed           rows claimed
     * @param published         rows marked PUBLISHED
     * @param retried           rows kept PENDING with a new next_attempt_at
     * @param failed            rows that became FAILED
     * @param brokerUnavailable true if the batch stopped because the broker could not be reached
     * @param failedRows        the rows that became FAILED, ids only
     */
    @Builder
    public record BatchResult(int claimed, int published, int retried, int failed, boolean brokerUnavailable,
                              List<FailedRow> failedRows) {
        /** Copies the list so the result cannot change. */
        public BatchResult {
            failedRows = List.copyOf(failedRows);
        }

        /**
         * The rows that became FAILED.
         *
         * @return an unmodifiable list
         */
        @Override
        public List<FailedRow> failedRows() {
            return List.copyOf(failedRows);
        }

        // Lombok completes this builder. The failed rows are copied on the way in, so no caller list is kept.
        public static class BatchResultBuilder {
            private List<FailedRow> failedRows = new ArrayList<>();

            // Sets the rows that became FAILED.
            public BatchResultBuilder failedRows(List<FailedRow> failedRows) {
                this.failedRows = new ArrayList<>(failedRows);
                return this;
            }
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final OutboxProperties properties;

    /**
     * Creates the repository.
     *
     * @param platformDataSource the platform pool, by qualifier because the unqualified one is the app pool
     * @param properties         attempts, backoff and batch size
     */
    public OutboxPollerRepository(@Qualifier("platformDataSource") DataSource platformDataSource,
                                  OutboxProperties properties) {
        Objects.requireNonNull(platformDataSource, "platformDataSource");
        this.jdbc = new JdbcTemplate(platformDataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(platformDataSource));
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    /**
     * Claims one batch and applies the handler's outcome to each row, all in one transaction.
     *
     * @param handler decides the outcome of every claimed row
     * @return what the batch did
     * @throws RuntimeException if the handler throws: the whole batch is rolled back and the exception propagates
     */
    public BatchResult processBatch(RowHandler handler) {
        Objects.requireNonNull(handler, "handler");
        return Objects.requireNonNull(transactions.execute(status -> runBatch(handler)), MESSAGE_NO_RESULT);
    }

    private BatchResult runBatch(RowHandler handler) {
        List<OutboxRow> rows = jdbc.query(CLAIM_SQL, ROW_MAPPER, properties.batchSize());
        int published = 0;
        int retried = 0;
        List<FailedRow> failedRows = new ArrayList<>();
        boolean brokerUnavailable = false;
        for (OutboxRow row : rows) {
            Outcome outcome = Objects.requireNonNull(handler.handle(row), MESSAGE_NO_OUTCOME);
            if (outcome == Outcome.BROKER_UNAVAILABLE) {
                brokerUnavailable = true;
                break;
            }
            if (outcome == Outcome.PUBLISHED) {
                requireOneRow(jdbc.update(PUBLISH_SQL, row.id()));
                published++;
            } else if (recordFailedAttempt(row)) {
                failedRows.add(new FailedRow(row.tenantId(), row.eventId()));
            } else {
                retried++;
            }
        }
        return BatchResult.builder().claimed(rows.size()).published(published).retried(retried)
                .failed(failedRows.size()).brokerUnavailable(brokerUnavailable).failedRows(failedRows).build();
    }

    // Counts one failed attempt (Ruling 135). Returns true if the row became FAILED.
    private boolean recordFailedAttempt(OutboxRow row) {
        int failures = row.retryCount() + 1;
        if (failures >= properties.maxAttempts()) {
            requireOneRow(jdbc.update(FAIL_SQL, failures, row.id()));
            return true;
        }
        requireOneRow(jdbc.update(RETRY_SQL, failures, backoffSeconds(failures), row.id()));
        return false;
    }

    // Ruling 136: base * 2^(n-1) after failure n. The formula lives in OutboxProperties (Ruling 152).
    private double backoffSeconds(int failures) {
        return properties.delayAfterFailure(failures).toMillis() / MILLIS_PER_SECOND;
    }

    private static void requireOneRow(int updated) {
        if (updated != ROWS_PER_UPDATE) {
            throw new EventPersistenceException(MESSAGE_NOT_UPDATED, false);
        }
    }
}