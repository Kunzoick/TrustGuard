package com.trustguard.infrastructure.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B-011a AC 6, the grants of the platform role (Rulings 127 and 140). Every privilege assertion connects AS
 * trustguard_platform, because the superuser would prove nothing. The superuser only seeds and reads the catalog.
 * The catalog proofs enumerate pg_tables, so partitions and future tables are covered too.
 */
class PlatformRoleGrantsIntegrationTest {

    private static final String INSUFFICIENT_PRIVILEGE = "42501";
    private static final String COUNT_TENANT_ROWS = "SELECT count(*) FROM outbox_events WHERE tenant_id = ?";
    private static final String OUTBOX = "outbox_events";
    private static final List<String> ALL_TABLE_PRIVILEGES = List.of("SELECT", "INSERT", "UPDATE", "DELETE",
            "TRUNCATE", "REFERENCES", "TRIGGER");
    private static final List<String> NO_TABLE_PRIVILEGES = List.of("INSERT", "DELETE", "TRUNCATE", "REFERENCES",
            "TRIGGER", "UPDATE");
    private static final List<String> UPDATABLE_COLUMNS = List.of("status", "retry_count", "published_at",
            "next_attempt_at");
    private static final List<String> PROTECTED_COLUMNS = List.of("payload", "tenant_id", "event_id", "id",
            "created_at", "event_received_at");

    /** Seeds a tenant with one PENDING outbox row, written by the app role inside its own tenant transaction. */
    private static EventTablesTestSupport.Fixture seedWithOutboxRow() throws SQLException {
        EventTablesTestSupport.Fixture owner = EventTablesTestSupport.seedTenant();
        try (Connection connection = EventTablesTestSupport.tenantConnection(owner.tenantId())) {
            EventTablesTestSupport.insertOutbox(connection, owner, UUID.randomUUID(), OffsetDateTime.now());
            connection.commit();
        }
        return owner;
    }

    private static int rowsOf(Connection connection, UUID tenantId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(COUNT_TENANT_ROWS)) {
            statement.setObject(1, tenantId);
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }
    }

    private static void assertDenied(String sql) throws SQLException {
        try (Connection connection = EventTablesTestSupport.platformConnection();
             Statement statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.execute(sql)).as(sql)
                    .isInstanceOfSatisfying(SQLException.class,
                            ex -> assertThat(ex.getSQLState()).isEqualTo(INSUFFICIENT_PRIVILEGE));
        }
    }

    private static List<String> publicTablesExceptOutbox() throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Connection admin = EventTablesTestSupport.adminConnection();
             Statement statement = admin.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename")) {
            while (result.next()) {
                String table = result.getString(1);
                if (!OUTBOX.equals(table)) {
                    tables.add(table);
                }
            }
        }
        return tables;
    }

    private static boolean hasTablePrivilege(Connection admin, String table, String privilege) throws SQLException {
        try (PreparedStatement statement = admin.prepareStatement("SELECT has_table_privilege(?, ?, ?)")) {
            statement.setString(1, EventTablesTestSupport.PLATFORM_USER);
            statement.setString(2, "public." + table);
            statement.setString(3, privilege);
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getBoolean(1);
            }
        }
    }

    private static boolean hasColumnPrivilege(Connection admin, String column) throws SQLException {
        try (PreparedStatement statement = admin.prepareStatement("SELECT has_column_privilege(?, ?, ?, 'UPDATE')")) {
            statement.setString(1, EventTablesTestSupport.PLATFORM_USER);
            statement.setString(2, "public." + OUTBOX);
            statement.setString(3, column);
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getBoolean(1);
            }
        }
    }

    @Test
    @DisplayName("the platform role sees the PENDING rows of two tenants")
    void theRoleSeesRowsOfTwoTenants() throws SQLException {
        EventTablesTestSupport.Fixture first = seedWithOutboxRow();
        EventTablesTestSupport.Fixture second = seedWithOutboxRow();

        try (Connection platform = EventTablesTestSupport.platformConnection()) {
            assertThat(rowsOf(platform, first.tenantId())).isEqualTo(1);
            assertThat(rowsOf(platform, second.tenantId())).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("the platform role can update status, retry_count, published_at and next_attempt_at")
    void theRoleCanUpdateTheFourAllowedColumns() throws SQLException {
        EventTablesTestSupport.Fixture owner = seedWithOutboxRow();

        try (Connection platform = EventTablesTestSupport.platformConnection();
             Statement statement = platform.createStatement()) {
            int updated = statement.executeUpdate("UPDATE outbox_events SET status = 'PUBLISHED', retry_count = 1, "
                    + "published_at = now(), next_attempt_at = now() WHERE tenant_id = '" + owner.tenantId() + "'");

            assertThat(updated).isEqualTo(1);
        }
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"payload = '{}'::jsonb", "tenant_id = tenant_id", "event_id = gen_random_uuid()",
            "id = gen_random_uuid()"})
    @DisplayName("updating payload, tenant_id, event_id or id is 42501")
    void theRoleCannotUpdateTheOtherColumns(String assignment) throws SQLException {
        EventTablesTestSupport.Fixture owner = seedWithOutboxRow();

        assertDenied("UPDATE outbox_events SET " + assignment + " WHERE tenant_id = '" + owner.tenantId() + "'");
    }

    @Test
    @DisplayName("INSERT and DELETE on outbox_events are 42501")
    void theRoleCannotInsertOrDelete() throws SQLException {
        EventTablesTestSupport.Fixture owner = seedWithOutboxRow();

        assertDenied("INSERT INTO outbox_events (tenant_id, event_id, event_received_at, payload) VALUES ('"
                + owner.tenantId() + "', gen_random_uuid(), now(), '{}'::jsonb)");
        assertDenied("DELETE FROM outbox_events WHERE tenant_id = '" + owner.tenantId() + "'");
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"trust_events", "idempotency_keys", "api_keys", "revoked_keys", "projects", "tenants",
            "admin_users", "security_events", "platform_config", "shedlock"})
    @DisplayName("SELECT on any other table is 42501")
    void theRoleCannotReadOtherTables(String table) throws SQLException {
        assertDenied("SELECT count(*) FROM " + table);
    }

    @Test
    @DisplayName("the role can log in and is neither superuser nor BYPASSRLS, createdb or createrole")
    void theRoleIsNarrow() throws SQLException {
        try (Connection admin = EventTablesTestSupport.adminConnection();
             Statement statement = admin.createStatement();
             ResultSet result = statement.executeQuery("SELECT rolcanlogin, rolsuper, rolbypassrls, rolcreatedb, "
                     + "rolcreaterole FROM pg_roles WHERE rolname = '" + EventTablesTestSupport.PLATFORM_USER + "'")) {
            assertThat(result.next()).isTrue();
            assertThat(result.getBoolean("rolcanlogin")).isTrue();
            assertThat(result.getBoolean("rolsuper")).isFalse();
            assertThat(result.getBoolean("rolbypassrls")).isFalse();
            assertThat(result.getBoolean("rolcreatedb")).isFalse();
            assertThat(result.getBoolean("rolcreaterole")).isFalse();
        }
    }

    @Test
    @DisplayName("the app role still sees only its own tenant's outbox rows")
    void theAppRoleIsStillTenantScoped() throws SQLException {
        EventTablesTestSupport.Fixture first = seedWithOutboxRow();
        EventTablesTestSupport.Fixture second = seedWithOutboxRow();

        try (Connection tenantA = EventTablesTestSupport.tenantConnection(first.tenantId())) {
            assertThat(rowsOf(tenantA, first.tenantId())).isEqualTo(1);
            assertThat(rowsOf(tenantA, second.tenantId())).isZero();
        }
    }

    // ---------- catalog proofs (Agent 3 A3-01, A3-02) ----------

    @Test
    @DisplayName("on every other table in schema public the platform role has no privilege at all")
    void everyOtherTableIsClosedToThePlatformRole() throws SQLException {
        List<String> tables = publicTablesExceptOutbox();
        List<String> leaks = new ArrayList<>();

        try (Connection admin = EventTablesTestSupport.adminConnection()) {
            for (String table : tables) {
                for (String privilege : ALL_TABLE_PRIVILEGES) {
                    if (hasTablePrivilege(admin, table, privilege)) {
                        leaks.add(table + ":" + privilege);
                    }
                }
            }
        }

        assertThat(tables).as("the enumeration must not be empty").isNotEmpty().contains("trust_events", "tenants");
        assertThat(leaks).as("privileges the platform role holds on other tables").isEmpty();
    }

    @Test
    @DisplayName("on outbox_events the platform role has SELECT and four updatable columns, nothing else")
    void outboxEventsHasExactlyTheIntendedPrivileges() throws SQLException {
        try (Connection admin = EventTablesTestSupport.adminConnection()) {
            assertThat(hasTablePrivilege(admin, OUTBOX, "SELECT")).as("table SELECT").isTrue();
            for (String privilege : NO_TABLE_PRIVILEGES) {
                assertThat(hasTablePrivilege(admin, OUTBOX, privilege)).as("table " + privilege).isFalse();
            }
            for (String column : UPDATABLE_COLUMNS) {
                assertThat(hasColumnPrivilege(admin, column)).as("column UPDATE on " + column).isTrue();
            }
            for (String column : PROTECTED_COLUMNS) {
                assertThat(hasColumnPrivilege(admin, column)).as("column UPDATE on " + column).isFalse();
            }
        }
    }

    @Test
    @DisplayName("TRUNCATE outbox_events as the platform role is 42501 and the rows stay")
    void truncateIsDeniedAndChangesNothing() throws SQLException {
        EventTablesTestSupport.Fixture owner = seedWithOutboxRow();

        assertDenied("TRUNCATE outbox_events");

        try (Connection platform = EventTablesTestSupport.platformConnection()) {
            assertThat(rowsOf(platform, owner.tenantId())).isEqualTo(1);
        }
    }
}