package com.trustguard.infrastructure.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import static com.trustguard.infrastructure.db.EventTablesTestSupport.appConnection;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.count;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.seedTenant;
import static com.trustguard.infrastructure.db.EventTablesTestSupport.tenantConnection;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** B-012 AC 4 and 6 (Rules 8.10, 11.6, 12.2, Ruling 171): feedback tables, as trustguard_app. */
class FeedbackTablesIntegrationTest {

    private static final String SQLSTATE_PERMISSION_DENIED = "42501";
    private static final String SQLSTATE_CHECK_VIOLATION = "23514";
    private static final String SQLSTATE_FOREIGN_KEY_VIOLATION = "23503";

    private static int insertAnnotation(Connection connection, UUID id, UUID tenantId, String type,
                                        UUID decisionId, OffsetDateTime decisionAt) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO feedback_annotations (id, tenant_id, actor_id, decision_id, decision_occurred_at, "
                        + "feedback_type, submitted_by_key_id) VALUES (?::uuid, ?::uuid, 'actor-1', ?::uuid, "
                        + "?::timestamptz, ?, 'key-1')")) {
            statement.setString(1, id.toString());
            statement.setString(2, tenantId.toString());
            statement.setString(3, decisionId == null ? null : decisionId.toString());
            statement.setString(4, decisionAt == null ? null : decisionAt.toString());
            statement.setString(5, type);
            return statement.executeUpdate();
        }
    }

    private static int insertAdjustment(Connection connection, UUID tenantId, UUID annotationId, String value)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO signal_adjustment_events (tenant_id, feedback_annotation_id, signal_name, "
                        + "signal_value_at_time, outcome_action) VALUES (?::uuid, ?::uuid, 'velocity_score', "
                        + "?::numeric, 'BLOCK')")) {
            statement.setString(1, tenantId.toString());
            statement.setString(2, annotationId.toString());
            statement.setString(3, value);
            return statement.executeUpdate();
        }
    }

    private static UUID committedFraud(UUID tenantId) throws SQLException {
        UUID id = UUID.randomUUID();
        try (Connection connection = tenantConnection(tenantId)) {
            assertEquals(1, insertAnnotation(connection, id, tenantId, "CONFIRMED_FRAUD", null, null));
            connection.commit();
        }
        return id;
    }

    @Test
    void annotations_and_adjustments_of_another_tenant_are_invisible() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        EventTablesTestSupport.Fixture b = seedTenant();
        UUID annotation = committedFraud(a.tenantId());
        try (Connection connection = tenantConnection(a.tenantId())) {
            assertEquals(1, insertAdjustment(connection, a.tenantId(), annotation, "0.9000"));
            connection.commit();
        }

        try (Connection connection = tenantConnection(a.tenantId())) {
            assertEquals(1, count(connection, "feedback_annotations"));
            assertEquals(1, count(connection, "signal_adjustment_events"));
        }
        try (Connection connection = tenantConnection(b.tenantId())) {
            assertEquals(0, count(connection, "feedback_annotations"));
            assertEquals(0, count(connection, "signal_adjustment_events"));
        }
        try (Connection connection = appConnection()) {
            assertEquals(0, count(connection, "feedback_annotations"));
            assertEquals(0, count(connection, "signal_adjustment_events"));
        }
    }

    @Test
    void a_row_for_another_tenant_cannot_be_inserted() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        EventTablesTestSupport.Fixture b = seedTenant();

        try (Connection connection = tenantConnection(b.tenantId())) {
            SQLException rejected = assertThrows(SQLException.class, () -> insertAnnotation(connection,
                    UUID.randomUUID(), a.tenantId(), "CONFIRMED_FRAUD", null, null));
            assertEquals(SQLSTATE_PERMISSION_DENIED, rejected.getSQLState());
        }
    }

    @Test
    void an_adjustment_cannot_reference_another_tenants_annotation() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        EventTablesTestSupport.Fixture b = seedTenant();
        UUID annotationOfB = committedFraud(b.tenantId());

        try (Connection connection = tenantConnection(a.tenantId())) {
            SQLException rejected = assertThrows(SQLException.class,
                    () -> insertAdjustment(connection, a.tenantId(), annotationOfB, "0.9000"));
            assertEquals(SQLSTATE_FOREIGN_KEY_VIOLATION, rejected.getSQLState());
        }
    }

    @Test
    void update_and_delete_are_denied_on_both_tables() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        committedFraud(a.tenantId());

        for (String sql : new String[] {
                "UPDATE feedback_annotations SET actor_id = 'tampered'",
                "DELETE FROM feedback_annotations",
                "UPDATE signal_adjustment_events SET signal_name = 'tampered'",
                "DELETE FROM signal_adjustment_events"}) {
            try (Connection connection = tenantConnection(a.tenantId());
                 Statement statement = connection.createStatement()) {
                SQLException denied = assertThrows(SQLException.class, () -> statement.executeUpdate(sql), sql);
                assertEquals(SQLSTATE_PERMISSION_DENIED, denied.getSQLState(), sql);
            }
        }
    }

    @Test
    void a_locator_without_a_matching_decision_is_accepted() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();

        try (Connection connection = tenantConnection(a.tenantId())) {
            assertEquals(1, insertAnnotation(connection, UUID.randomUUID(), a.tenantId(), "FALSE_POSITIVE",
                    UUID.randomUUID(), OffsetDateTime.now(ZoneOffset.UTC)));
        }
    }

    @Test
    void a_false_positive_needs_a_locator() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();

        try (Connection connection = tenantConnection(a.tenantId())) {
            SQLException rejected = assertThrows(SQLException.class, () -> insertAnnotation(connection,
                    UUID.randomUUID(), a.tenantId(), "FALSE_POSITIVE", null, null));
            assertEquals(SQLSTATE_CHECK_VIOLATION, rejected.getSQLState());
        }
    }

    @Test
    void the_locator_columns_come_together_and_the_type_is_checked() throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();

        try (Connection connection = tenantConnection(a.tenantId())) {
            SQLException half = assertThrows(SQLException.class, () -> insertAnnotation(connection,
                    UUID.randomUUID(), a.tenantId(), "CONFIRMED_FRAUD", UUID.randomUUID(), null));
            assertEquals(SQLSTATE_CHECK_VIOLATION, half.getSQLState());
        }
        try (Connection connection = tenantConnection(a.tenantId())) {
            SQLException unknown = assertThrows(SQLException.class, () -> insertAnnotation(connection,
                    UUID.randomUUID(), a.tenantId(), "SHRUG", null, null));
            assertEquals(SQLSTATE_CHECK_VIOLATION, unknown.getSQLState());
        }
    }

    @Test
    void a_signal_value_outside_zero_to_one_is_accepted_but_one_beyond_the_column_type_is_not()
            throws SQLException {
        EventTablesTestSupport.Fixture a = seedTenant();
        UUID annotation = committedFraud(a.tenantId());

        try (Connection connection = tenantConnection(a.tenantId())) {
            assertEquals(1, insertAdjustment(connection, a.tenantId(), annotation, "1.5000"));
        }
        try (Connection connection = tenantConnection(a.tenantId())) {
            SQLException tooBig = assertThrows(SQLException.class,
                    () -> insertAdjustment(connection, a.tenantId(), annotation, "12.0000"));
            assertEquals("22003", tooBig.getSQLState());
        }
    }
}