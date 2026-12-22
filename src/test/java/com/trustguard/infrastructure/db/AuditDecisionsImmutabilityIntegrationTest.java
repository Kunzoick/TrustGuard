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

import org.junit.jupiter.api.Test;

import com.trustguard.infrastructure.db.AuditDecisionsTestSupport.Decision;

import static com.trustguard.infrastructure.db.AuditDecisionsTestSupport.SQLSTATE_CHECK_VIOLATION;
import static com.trustguard.infrastructure.db.AuditDecisionsTestSupport.SQLSTATE_FOREIGN_KEY_VIOLATION;
import static com.trustguard.infrastructure.db.AuditDecisionsTestSupport.SQLSTATE_PERMISSION_DENIED;
import static com.trustguard.infrastructure.db.AuditDecisionsTestSupport.insert;
import static com.trustguard.infrastructure.db.AuditDecisionsTestSupport.occurredAt;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.adminConnection;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.appConnection;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.count;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.seedTenant;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.tenantConnection;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B-012 AC 2, 3 and 6 (Rules 11.1, 11.2, 11.5, Rulings 172, 175, 176): audit_decisions is append-only for the
 * application role, isolated by tenant (parent policies apply to rows in partitions), bound to its project's
 * tenant, and its CHECK constraints enforce the tier and outcome shapes.
 */
class AuditDecisionsImmutabilityIntegrationTest {

    private static boolean tablePrivilege(String privilege) throws SQLException {
        try (Connection admin = adminConnection();
             PreparedStatement statement = admin.prepareStatement(
                     "SELECT has_table_privilege('trustguard_app', 'public.audit_decisions', ?::text)")) {
            statement.setString(1, privilege);
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getBoolean(1);
            }
        }
    }

    private static void insertCommitted(EventTablesTestSupport.Fixture owner) throws SQLException {
        try (Connection connection = tenantConnection(owner.tenantId())) {
            assertEquals(1, insert(connection, owner.tenantId(), owner.projectId(), occurredAt(), Decision.ok()));
            connection.commit();
        }
    }

    private static String rejectedWith(EventTablesTestSupport.Fixture owner, Decision decision) throws SQLException {
        try (Connection connection = tenantConnection(owner.tenantId())) {
            SQLException rejected = assertThrows(SQLException.class,
                    () -> insert(connection, owner.tenantId(), owner.projectId(), occurredAt(), decision));
            return rejected.getSQLState();
        }
    }

    private static void accepted(EventTablesTestSupport.Fixture owner, Decision decision) throws SQLException {
        try (Connection connection = tenantConnection(owner.tenantId())) {
            assertEquals(1, insert(connection, owner.tenantId(), owner.projectId(), occurredAt(), decision));
        }
    }

    // ---------- grants and policies ----------

    @Test
    void the_application_role_may_only_select_and_insert() throws SQLException {
        assertTrue(tablePrivilege("SELECT"));
        assertTrue(tablePrivilege("INSERT"));
        assertFalse(tablePrivilege("UPDATE"));
        assertFalse(tablePrivilege("DELETE"));
        assertFalse(tablePrivilege("TRUNCATE"));
    }

    @Test
    void the_policies_are_for_select_and_for_insert_only() throws SQLException {
        List<String> commands = new ArrayList<>();
        try (Connection admin = adminConnection();
             Statement statement = admin.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT cmd FROM pg_policies WHERE schemaname = 'public' AND tablename = 'audit_decisions' "
                             + "ORDER BY cmd")) {
            while (result.next()) {
                commands.add(result.getString(1));
            }
        }

        assertEquals(List.of("INSERT", "SELECT"), commands);
    }

    @Test
    void update_delete_and_truncate_fail_with_insufficient_privilege() throws SQLException {
        EventTablesTestSupport.Fixture owner = seedTenant();
        insertCommitted(owner);

        try (Connection connection = tenantConnection(owner.tenantId());
             Statement statement = connection.createStatement()) {
            SQLException denied = assertThrows(SQLException.class,
                    () -> statement.executeUpdate("UPDATE audit_decisions SET outcome_reasons = '[]'::jsonb"));
            assertEquals(SQLSTATE_PERMISSION_DENIED, denied.getSQLState());
        }
        try (Connection connection = tenantConnection(owner.tenantId());
             Statement statement = connection.createStatement()) {
            SQLException denied = assertThrows(SQLException.class,
                    () -> statement.executeUpdate("DELETE FROM audit_decisions"));
            assertEquals(SQLSTATE_PERMISSION_DENIED, denied.getSQLState());
        }
        try (Connection connection = appConnection(); Statement statement = connection.createStatement()) {
            SQLException denied = assertThrows(SQLException.class,
                    () -> statement.execute("TRUNCATE audit_decisions"));
            assertEquals(SQLSTATE_PERMISSION_DENIED, denied.getSQLState());
        }
    }

    // ---------- isolation ----------

    @Test
    void parent_policies_apply_to_rows_routed_into_partitions() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        EventTablesTestSupport.Fixture b = seedTenant();
        insertCommitted(a);

        try (Connection connection = tenantConnection(a.tenantId())) {
            assertEquals(1, count(connection, "audit_decisions"));
        }
        try (Connection connection = tenantConnection(b.tenantId())) {
            assertEquals(0, count(connection, "audit_decisions"));
        }
        try (Connection connection = appConnection()) {
            assertEquals(0, count(connection, "audit_decisions"));
        }
    }

    @Test
    void a_row_for_another_tenant_cannot_be_inserted() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        EventTablesTestSupport.Fixture b = seedTenant();

        try (Connection connection = tenantConnection(b.tenantId())) {
            SQLException rejected = assertThrows(SQLException.class,
                    () -> insert(connection, a.tenantId(), a.projectId(), occurredAt(), Decision.ok()));
            assertEquals(SQLSTATE_PERMISSION_DENIED, rejected.getSQLState());
        }
    }

    @Test
    void a_project_of_another_tenant_is_rejected_by_the_composite_foreign_key() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        EventTablesTestSupport.Fixture b = seedTenant();

        try (Connection connection = tenantConnection(a.tenantId())) {
            SQLException rejected = assertThrows(SQLException.class,
                    () -> insert(connection, a.tenantId(), b.projectId(), occurredAt(), Decision.ok()));
            assertEquals(SQLSTATE_FOREIGN_KEY_VIOLATION, rejected.getSQLState());
        }
    }

    // ---------- tier and outcome shapes ----------

    @Test
    void a_standard_row_accepts_a_null_snapshot_and_null_signals() throws SQLException {
        accepted(seedTenant(), new Decision("STANDARD", null, null, "OK", "ALLOW", "0.1000", "HIGH"));
    }

    @Test
    void a_full_row_rejects_a_null_snapshot_or_null_signals() throws SQLException {
        EventTablesTestSupport.Fixture owner = seedTenant();

        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("FULL", null, "{}", "OK", "ALLOW", "0.1000", "HIGH")));
        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("FULL", "{}", null, "OK", "ALLOW", "0.1000", "HIGH")));
    }

    @Test
    void the_aggregate_tier_and_unknown_values_are_rejected() throws SQLException {
        EventTablesTestSupport.Fixture owner = seedTenant();

        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("AGGREGATE", "{}", "{}", "OK", "ALLOW", "0.1000", "HIGH")));
        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("FULL", "{}", "{}", "MAYBE", "ALLOW", "0.1000", "HIGH")));
        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("FULL", "{}", "{}", "OK", "SHRUG", "0.1000", "HIGH")));
        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("FULL", "{}", "{}", "OK", "ALLOW", "1.5000", "HIGH")));
    }

    @Test
    void an_ok_outcome_needs_score_action_and_a_real_confidence() throws SQLException {
        EventTablesTestSupport.Fixture owner = seedTenant();

        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("FULL", "{}", "{}", "OK", "ALLOW", null, "HIGH")));
        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("FULL", "{}", "{}", "OK", null, "0.1000", "HIGH")));
        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("FULL", "{}", "{}", "OK", "ALLOW", "0.1000", "NONE")));
        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("FULL", "{}", "{}", "OK", "ALLOW", "0.1000", null)));
    }

    @Test
    void a_degraded_outcome_has_no_score_confidence_none_and_an_action() throws SQLException {
        EventTablesTestSupport.Fixture owner = seedTenant();

        accepted(owner, new Decision("FULL", "{}", "{}", "DEGRADED", "BLOCK", null, "NONE"));
        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("FULL", "{}", "{}", "DEGRADED", "BLOCK", null, null)));
        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("FULL", "{}", "{}", "DEGRADED", "BLOCK", null, "HIGH")));
        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("FULL", "{}", "{}", "DEGRADED", "BLOCK", "0.2000", "NONE")));
        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("FULL", "{}", "{}", "DEGRADED", null, null, "NONE")));
    }

    @Test
    void an_error_outcome_has_no_score_and_no_action() throws SQLException {
        EventTablesTestSupport.Fixture owner = seedTenant();

        accepted(owner, new Decision("STANDARD", null, null, "ERROR", null, null, null));
        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("STANDARD", null, null, "ERROR", "ALLOW", null, null)));
        assertEquals(SQLSTATE_CHECK_VIOLATION,
                rejectedWith(owner, new Decision("STANDARD", null, null, "ERROR", null, "0.1000", null)));
    }

    @Test
    void the_same_decision_id_in_the_same_month_cannot_be_inserted_twice() throws SQLException {
        EventTablesTestSupport.Fixture owner = seedTenant();
        UUID decisionId = UUID.randomUUID();
        OffsetDateTime at = occurredAt();

        try (Connection connection = tenantConnection(owner.tenantId())) {
            assertEquals(1, insert(connection, decisionId, owner.tenantId(), owner.projectId(), at, Decision.ok()));
            SQLException duplicate = assertThrows(SQLException.class, () -> insert(connection, decisionId,
                    owner.tenantId(), owner.projectId(), at, Decision.ok()));
            assertEquals("23505", duplicate.getSQLState());
        }
    }
}