package com.trustguard.infrastructure.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.trustguard.infrastructure.db.AuditDecisionsTestSupport.Decision;

import static com.trustguard.infrastructure.db.AuditDecisionsTestSupport.SQLSTATE_CHECK_VIOLATION;
import static com.trustguard.infrastructure.db.AuditDecisionsTestSupport.insert;
import static com.trustguard.infrastructure.db.AuditDecisionsTestSupport.occurredAt;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.adminConnection;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.appConnection;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.currentUtcMonthStart;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.seedTenant;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.tenantConnection;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B-012 AC 2 (Ruling 170): the partition function of V17 and the monthly partitions. Months come from the
 * database clock, so the test does not depend on the date it runs.
 */
class AuditDecisionsPartitionIntegrationTest {

    private static final String SQLSTATE_INVALID_PARAMETER = "22023";
    private static final List<String> ALL_PRIVILEGES = List.of("SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE");
    private static final int MONTHS_WITHOUT_PARTITION = 6;

    private static String partitionName(LocalDate monthStart) {
        return String.format("audit_decisions_%04d_%02d", monthStart.getYear(), monthStart.getMonthValue());
    }

    private static List<String> partitionNames() throws SQLException {
        List<String> names = new ArrayList<>();
        try (Connection admin = adminConnection();
             Statement statement = admin.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid "
                             + "WHERE i.inhparent = 'public.audit_decisions'::regclass")) {
            while (result.next()) {
                names.add(result.getString(1));
            }
        }
        return names;
    }

    private static String callFunction(LocalDate month) throws SQLException {
        try (Connection connection = appConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT create_audit_decisions_partition(?::date)")) {
            statement.setString(1, month.toString());
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getString(1);
            }
        }
    }

    private static boolean tablePrivilege(String table, String privilege) throws SQLException {
        try (Connection admin = adminConnection();
             PreparedStatement statement = admin.prepareStatement(
                     "SELECT has_table_privilege('trustguard_app', ?::text, ?::text)")) {
            statement.setString(1, "public." + table);
            statement.setString(2, privilege);
            try (ResultSet result = statement.executeQuery()) {
                result.next();
                return result.getBoolean(1);
            }
        }
    }

    @Test
    void the_first_two_partitions_exist() throws SQLException {
        LocalDate current = currentUtcMonthStart();

        List<String> names = partitionNames();

        assertTrue(names.contains(partitionName(current)), names.toString());
        assertTrue(names.contains(partitionName(current.plusMonths(1))), names.toString());
    }

    @Test
    void an_existing_month_is_accepted_again_and_returns_its_name() throws SQLException {
        LocalDate current = currentUtcMonthStart();

        assertEquals(partitionName(current), callFunction(current));
    }

    @Test
    void a_date_that_is_not_the_first_of_a_month_is_rejected() throws SQLException {
        LocalDate notFirst = currentUtcMonthStart().plusDays(1);

        SQLException rejected = assertThrows(SQLException.class, () -> callFunction(notFirst));

        assertEquals(SQLSTATE_INVALID_PARAMETER, rejected.getSQLState());
    }

    @Test
    void a_month_before_the_previous_one_or_beyond_twelve_months_ahead_is_rejected() throws SQLException {
        LocalDate current = currentUtcMonthStart();

        SQLException tooEarly = assertThrows(SQLException.class, () -> callFunction(current.minusMonths(2)));
        SQLException tooLate = assertThrows(SQLException.class, () -> callFunction(current.plusMonths(13)));

        assertEquals(SQLSTATE_INVALID_PARAMETER, tooEarly.getSQLState());
        assertEquals(SQLSTATE_INVALID_PARAMETER, tooLate.getSQLState());
    }

    @Test
    void execute_is_held_by_the_application_role_and_not_by_public_or_the_platform_role() throws SQLException {
        try (Connection admin = adminConnection(); Statement statement = admin.createStatement();
             ResultSet result = statement.executeQuery(
                     "SELECT proacl::text, has_function_privilege('trustguard_app', "
                             + "'create_audit_decisions_partition(date)', 'EXECUTE'), "
                             + "has_function_privilege('trustguard_platform', "
                             + "'create_audit_decisions_partition(date)', 'EXECUTE') "
                             + "FROM pg_proc WHERE proname = 'create_audit_decisions_partition'")) {
            assertTrue(result.next());
            String acl = result.getString(1);
            assertTrue(acl != null && acl.contains("trustguard_app=X/"), String.valueOf(acl));
            assertFalse(acl.contains(",=X/") || acl.startsWith("{=X/"), acl);
            assertTrue(result.getBoolean(2));
            assertFalse(result.getBoolean(3));
        }
    }

    @Test
    void a_row_lands_in_the_partition_of_its_month() throws SQLException {
        EventTablesTestSupport.Fixture owner = seedTenant();
        UUID decisionId = UUID.randomUUID();

        try (Connection connection = tenantConnection(owner.tenantId())) {
            assertEquals(1, insert(connection, decisionId, owner.tenantId(), owner.projectId(), occurredAt(),
                    Decision.ok()));
            connection.commit();
        }

        try (Connection admin = adminConnection();
             PreparedStatement statement = admin.prepareStatement(
                     "SELECT tableoid::regclass::text FROM audit_decisions WHERE decision_id = ?::uuid")) {
            statement.setString(1, decisionId.toString());
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                assertTrue(result.getString(1).endsWith(partitionName(currentUtcMonthStart())), result.getString(1));
            }
        }
    }

    @Test
    void a_row_for_a_month_without_a_partition_fails() throws SQLException {
        EventTablesTestSupport.Fixture owner = seedTenant();
        LocalDate farMonth = currentUtcMonthStart().plusMonths(MONTHS_WITHOUT_PARTITION);
        assertFalse(partitionNames().contains(partitionName(farMonth)));

        try (Connection connection = tenantConnection(owner.tenantId())) {
            SQLException rejected = assertThrows(SQLException.class, () -> insert(connection, owner.tenantId(),
                    owner.projectId(), farMonth.atStartOfDay().atOffset(java.time.ZoneOffset.UTC), Decision.ok()));
            assertEquals(SQLSTATE_CHECK_VIOLATION, rejected.getSQLState());
        }
    }

    @Test
    void the_application_role_holds_no_privilege_on_any_partition() throws SQLException {
        List<String> partitions = partitionNames();

        assertFalse(partitions.isEmpty());
        for (String partition : partitions) {
            for (String privilege : ALL_PRIVILEGES) {
                assertFalse(tablePrivilege(partition, privilege), partition + " " + privilege);
            }
        }
    }
}