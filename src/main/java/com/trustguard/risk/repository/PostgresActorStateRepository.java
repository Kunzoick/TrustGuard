package com.trustguard.risk.repository;
import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import javax.sql.DataSource;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.trustguard.risk.domain.ActorState;
import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.error.ActorStateBuildException;
import com.trustguard.shared.error.TransactionRequiredException;
import com.trustguard.tenant.context.TenantContext;
import com.trustguard.tenant.context.TenantContextHolder;

/**
 * The PostgreSQL side of the actor state (table actor_state, V16; Rules 8.1, 8.5, Rulings 193, 194, 203). Explicit
 * SQL like the signals repositories, with its own JdbcTemplate built from the primary DataSource (Ruling 103); it is
 * the only class of the risk module that may use a JdbcTemplate (Ruling 204).
 *
 * <p>Three layers keep a tenant out of another tenant's row (Rule 4.1). Every public method takes the TenantId first.
 * Every statement filters tenant_id and actor_id explicitly. Row level security is the second layer: it needs the
 * tenant setting that TenantRlsAspect puts on the transaction, so every call must run inside a method-level
 * transactional method of a class named *Service. Before any statement this class checks that a transaction is
 * active and that the TenantContext in the holder carries the same tenant as the argument. A missing or different
 * context throws IllegalStateException with fixed text (Ruling 203): a mismatch must never read as "no history".
 *
 * <p>Errors from the database are Spring data access exceptions. A row that violates the state rules (it cannot,
 * with the V16 checks, but a future migration might) throws ActorStateBuildException naming the field.
 */
@Repository
public class PostgresActorStateRepository {
    private static final String FIND_SQL = "SELECT state_version, behavioral_trust, device_familiarity, "
            + "velocity_1s, velocity_10s, velocity_1h, distinct_ip_7d, last_seen_at, suspicion_flags "
            + "FROM actor_state WHERE tenant_id = ? AND actor_id = ?";
    private static final String TIMEOUT_SQL = "SELECT set_config('statement_timeout', ?, true)";
    private static final String INSERT_SQL = "INSERT INTO actor_state (tenant_id, actor_id, state_version, "
            + "behavioral_trust, device_familiarity, velocity_1s, velocity_10s, velocity_1h, distinct_ip_7d, "
            + "last_seen_at, suspicion_flags) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
            + "ON CONFLICT (tenant_id, actor_id) DO NOTHING";
    private static final String UPDATE_SQL = "UPDATE actor_state SET state_version = ?, behavioral_trust = ?, "
            + "device_familiarity = ?, velocity_1s = ?, velocity_10s = ?, velocity_1h = ?, distinct_ip_7d = ?, "
            + "last_seen_at = ?, suspicion_flags = ? "
            + "WHERE tenant_id = ? AND actor_id = ? AND state_version = ?";
    private static final long EXPECTED_ABSENT = -1;
    private static final int SINGLE_ROW = 1;
    private static final long MIN_TIMEOUT_MILLIS = 1;
    private static final String TEXT_ARRAY_TYPE = "text";
    private static final String MESSAGE_TRANSACTION_REQUIRED =
            "PostgresActorStateRepository was called without an active transaction.";
    private static final String MESSAGE_CONTEXT = "The tenant context is missing or does not match the tenant id.";
    private static final String MESSAGE_EXPECTED = "expectedVersion must be -1 or a valid state version.";
    private static final String MESSAGE_NEXT_VERSION = "next state version must be expectedVersion + 1.";
    private static final String MESSAGE_CREATE_VERSION = "a state created with expectedVersion -1 must be version 0.";
    private static final String MESSAGE_ROW_INVALID = "Actor state row is invalid: ";
    private static final String MESSAGE_LAST_SEEN = "lastSeenAt is missing or damaged.";
    private static final String MESSAGE_FLAGS = "suspicionFlags is missing or damaged.";
    private final JdbcTemplate jdbc;

    //creates the repository. It builds its own JdbcTemplate and registers none.
    public PostgresActorStateRepository(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource"));
    }
    //Reads the state of one actor of one tenant, or empty if there is no row.
    public Optional<ActorState> find(TenantId tenantId, ActorId actorId) {
        requireContext(tenantId, actorId);
        return query(tenantId, actorId);
    }
    /*
    Reads like find, after limiting the statements of the current transaction to the given time with
    set_config('statement_timeout', ?, true). The setting is transaction-local, so it never reaches the next user of
    the pooled connection. At least one millisecond is used, because zero would mean "no limit".
     */
    public Optional<ActorState> find(TenantId tenantId, ActorId actorId, Duration statementTimeout) {
        Objects.requireNonNull(statementTimeout, "statementTimeout");
        requireContext(tenantId, actorId);
        long millis = Math.max(MIN_TIMEOUT_MILLIS, statementTimeout.toMillis());
        jdbc.queryForObject(TIMEOUT_SQL, String.class, Long.toString(millis));
        return query(tenantId, actorId);
    }
    /*
    Writes one state with optimistic locking (D7). expectedVersion -1 inserts the state, which must be version 0, and
    returns false if a row exists. expectedVersion N updates only the row whose state_version is N and requires the
    new state to be version N + 1; it returns false if no row matched.
     */
    public boolean upsert(TenantId tenantId, ActorId actorId, ActorState next, long expectedVersion) {
        Objects.requireNonNull(next, "next");
        requireVersions(next, expectedVersion);
        requireContext(tenantId, actorId);
        UUID tenant = UUID.fromString(tenantId.value());
        int rows = jdbc.execute((ConnectionCallback<Integer>) connection -> {
            Array flags = connection.createArrayOf(TEXT_ARRAY_TYPE, next.suspicionFlags().toArray());
            try (PreparedStatement statement = connection.prepareStatement(
                    expectedVersion == EXPECTED_ABSENT ? INSERT_SQL : UPDATE_SQL)) {
                if (expectedVersion == EXPECTED_ABSENT) {
                    statement.setObject(1, tenant);
                    statement.setString(2, actorId.value());
                    bindState(statement, next, flags, 3);
                } else {
                    bindState(statement, next, flags, 1);
                    statement.setObject(10, tenant);
                    statement.setString(11, actorId.value());
                    statement.setLong(12, expectedVersion);
                }
                return statement.executeUpdate();
            } finally {
                flags.free();
            }
        });
        return rows == SINGLE_ROW;
    }
    //Binds the state fields in the column order used by both statements, starting at the given parameter index.
    private static void bindState(PreparedStatement statement, ActorState state, Array flags, int first)
            throws SQLException {
        int index = first;
        statement.setLong(index++, state.stateVersion());
        statement.setBigDecimal(index++, state.behavioralTrust());
        statement.setBigDecimal(index++, state.deviceFamiliarity());
        statement.setInt(index++, state.velocity1s());
        statement.setInt(index++, state.velocity10s());
        statement.setInt(index++, state.velocity1h());
        statement.setInt(index++, state.distinctIp7d());
        statement.setObject(index++, utc(state.lastSeenAt().truncatedTo(ChronoUnit.MICROS)));
        statement.setArray(index, flags);
    }
    private Optional<ActorState> query(TenantId tenantId, ActorId actorId) {
        UUID tenant = UUID.fromString(tenantId.value());
        List<ActorState> rows = jdbc.query(FIND_SQL, ps -> {
            ps.setObject(1, tenant);
            ps.setString(2, actorId.value());
        }, (rs, rowNum) -> toState(rs));
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }
    private static ActorState toState(ResultSet rs) throws SQLException {
        try {
            OffsetDateTime lastSeen = rs.getObject("last_seen_at", OffsetDateTime.class);
            if (lastSeen == null) {
                throw new IllegalArgumentException(MESSAGE_LAST_SEEN);
            }
            return ActorState.builder()
                    .stateVersion(rs.getLong("state_version"))
                    .behavioralTrust(rs.getBigDecimal("behavioral_trust"))
                    .deviceFamiliarity(rs.getBigDecimal("device_familiarity"))
                    .velocity1s(rs.getInt("velocity_1s"))
                    .velocity10s(rs.getInt("velocity_10s"))
                    .velocity1h(rs.getInt("velocity_1h"))
                    .distinctIp7d(rs.getInt("distinct_ip_7d"))
                    .lastSeenAt(lastSeen.toInstant())
                    .suspicionFlags(flagsOf(rs.getArray("suspicion_flags")))
                    .build();
        } catch (IllegalArgumentException ex) {
            // Every message in ActorState and in this class is fixed text with a field name, so it is safe.
            throw new ActorStateBuildException(MESSAGE_ROW_INVALID + ex.getMessage());
        }
    }
    private static List<String> flagsOf(Array array) throws SQLException {
        if (array == null) {
            throw new IllegalArgumentException(MESSAGE_FLAGS);
        }
        try {
            Object[] elements = (Object[]) array.getArray();
            for (Object element : elements) {
                if (element == null) {
                    throw new IllegalArgumentException(MESSAGE_FLAGS);
                }
            }
            return Arrays.stream(elements).map(String::valueOf).toList();
        } finally {
            array.free();
        }
    }
    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
    private static void requireVersions(ActorState next, long expectedVersion) {
        if (expectedVersion < EXPECTED_ABSENT || expectedVersion >= ActorState.MAX_STATE_VERSION) {
            throw new IllegalArgumentException(MESSAGE_EXPECTED);
        }
        if (expectedVersion == EXPECTED_ABSENT) {
            if (next.stateVersion() != 0) {
                throw new IllegalArgumentException(MESSAGE_CREATE_VERSION);
            }
        } else if (next.stateVersion() != expectedVersion + 1) {
            throw new IllegalArgumentException(MESSAGE_NEXT_VERSION);
        }
    }
    private static void requireContext(TenantId tenantId, ActorId actorId) {
        Objects.requireNonNull(tenantId, "tenantId");
        Objects.requireNonNull(actorId, "actorId");
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new TransactionRequiredException(MESSAGE_TRANSACTION_REQUIRED);
        }
        TenantContext context = TenantContextHolder.get();
        if (context == null || !tenantId.equals(context.tenantId())) {
            throw new IllegalStateException(MESSAGE_CONTEXT);
        }
    }
}
