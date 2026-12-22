package com.trustguard.infrastructure.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static com.trustguard.infrastructure.db.EventTablesTestSupport.appConnection;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.count;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.seedTenant;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.tenantConnection;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** B-012 AC 1 and 6 (Ruling 173): actor_state isolation, CHECK constraints and grants, all as trustguard_app. */
class ActorStateRlsIsolationTest {

    private static final String SQLSTATE_PERMISSION_DENIED = "42501";
    private static final String SQLSTATE_CHECK_VIOLATION = "23514";
    private static final String SQLSTATE_UNIQUE_VIOLATION = "23505";

    private static int insert(Connection connection, UUID tenantId, String actorId, String trust)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO actor_state (tenant_id, actor_id, behavioral_trust, device_familiarity, last_seen_at) "
                        + "VALUES (?::uuid, ?, ?::numeric, 0.5, now())")) {
            statement.setString(1, tenantId.toString());
            statement.setString(2, actorId);
            statement.setString(3, trust);
            return statement.executeUpdate();
        }
    }

    private static String stateOf(SQLException ex) {
        return ex.getSQLState();
    }

    private static void seedOneRow(UUID tenantId) throws SQLException {
        try (Connection connection = tenantConnection(tenantId)) {
            assertEquals(1, insert(connection, tenantId, "actor-1", "0.5"));
            connection.commit();
        }
    }

    @Test
    void another_tenants_actor_state_is_invisible() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        EventTablesTestSupport.Fixture b = seedTenant();
        seedOneRow(a.tenantId());

        try (Connection connection = tenantConnection(a.tenantId())) {
            assertEquals(1, count(connection, "actor_state"));
        }
        try (Connection connection = tenantConnection(b.tenantId())) {
            assertEquals(0, count(connection, "actor_state"));
        }
    }

    @Test
    void a_row_for_another_tenant_cannot_be_inserted() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        EventTablesTestSupport.Fixture b = seedTenant();

        try (Connection connection = tenantConnection(b.tenantId())) {
            SQLException rejected = assertThrows(SQLException.class,
                    () -> insert(connection, a.tenantId(), "actor-1", "0.5"));
            assertEquals(SQLSTATE_PERMISSION_DENIED, stateOf(rejected));
        }
    }

    @Test
    void no_tenant_context_matches_no_rows_and_cannot_insert() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        seedOneRow(a.tenantId());

        try (Connection connection = appConnection()) {
            assertEquals(0, count(connection, "actor_state"));
            try (Statement statement = connection.createStatement()) {
                statement.execute("SELECT set_config('app.tenant_id', '', false)");
            }
            assertEquals(0, count(connection, "actor_state"));
            SQLException rejected = assertThrows(SQLException.class,
                    () -> insert(connection, a.tenantId(), "actor-2", "0.5"));
            assertEquals(SQLSTATE_PERMISSION_DENIED, stateOf(rejected));
        }
    }

    @Test
    void update_works_for_the_owner_and_touches_nothing_of_another_tenant() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        EventTablesTestSupport.Fixture b = seedTenant();
        seedOneRow(a.tenantId());

        try (Connection connection = tenantConnection(b.tenantId());
             Statement statement = connection.createStatement()) {
            assertEquals(0, statement.executeUpdate("UPDATE actor_state SET state_version = 9"));
        }
        try (Connection connection = tenantConnection(a.tenantId());
             Statement statement = connection.createStatement()) {
            assertEquals(1, statement.executeUpdate("UPDATE actor_state SET state_version = state_version + 1"));
        }
    }

    @Test
    void delete_and_truncate_are_denied() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        seedOneRow(a.tenantId());

        try (Connection connection = tenantConnection(a.tenantId());
             Statement statement = connection.createStatement()) {
            SQLException denied = assertThrows(SQLException.class,
                    () -> statement.execute("DELETE FROM actor_state"));
            assertEquals(SQLSTATE_PERMISSION_DENIED, stateOf(denied));
        }
        try (Connection connection = appConnection(); Statement statement = connection.createStatement()) {
            SQLException denied = assertThrows(SQLException.class,
                    () -> statement.execute("TRUNCATE actor_state"));
            assertEquals(SQLSTATE_PERMISSION_DENIED, stateOf(denied));
        }
    }

    @Test
    void the_primary_key_is_tenant_and_actor() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        seedOneRow(a.tenantId());

        try (Connection connection = tenantConnection(a.tenantId())) {
            SQLException duplicate = assertThrows(SQLException.class,
                    () -> insert(connection, a.tenantId(), "actor-1", "0.5"));
            assertEquals(SQLSTATE_UNIQUE_VIOLATION, stateOf(duplicate));
        }
    }

    @Test
    void check_constraints_reject_bad_values() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();

        try (Connection connection = tenantConnection(a.tenantId())) {
            SQLException tooHigh = assertThrows(SQLException.class,
                    () -> insert(connection, a.tenantId(), "actor-1", "1.5"));
            assertEquals(SQLSTATE_CHECK_VIOLATION, stateOf(tooHigh));
        }
        try (Connection connection = tenantConnection(a.tenantId())) {
            SQLException negative = assertThrows(SQLException.class,
                    () -> insert(connection, a.tenantId(), "actor-1", "-0.1"));
            assertEquals(SQLSTATE_CHECK_VIOLATION, stateOf(negative));
        }
        try (Connection connection = tenantConnection(a.tenantId())) {
            SQLException emptyActor = assertThrows(SQLException.class,
                    () -> insert(connection, a.tenantId(), "", "0.5"));
            assertEquals(SQLSTATE_CHECK_VIOLATION, stateOf(emptyActor));
        }
        seedOneRow(a.tenantId());
        try (Connection connection = tenantConnection(a.tenantId());
             Statement statement = connection.createStatement()) {
            SQLException negativeCounter = assertThrows(SQLException.class,
                    () -> statement.executeUpdate("UPDATE actor_state SET velocity_1s = -1"));
            assertEquals(SQLSTATE_CHECK_VIOLATION, stateOf(negativeCounter));
        }
    }
}