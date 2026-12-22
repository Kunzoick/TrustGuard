package com.trustguard.infrastructure.db;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/** Shared insert helper of the B-012 audit tests: one audit_decisions row from plain text values. */
final class AuditDecisionsTestSupport {

    static final String SQLSTATE_PERMISSION_DENIED = "42501";
    static final String SQLSTATE_CHECK_VIOLATION = "23514";
    static final String SQLSTATE_FOREIGN_KEY_VIOLATION = "23503";

    /** The outcome part of a row; null means SQL NULL. */
    record Decision(String tier, String snapshot, String signals, String status, String action, String score,
                    String confidence) {
        static Decision ok() {
            return new Decision("FULL", "{}", "{}", "OK", "ALLOW", "0.1000", "HIGH");
        }
    }

    private AuditDecisionsTestSupport() {
    }

    /** A moment inside the current UTC month, so it lands in the first partition. */
    static OffsetDateTime occurredAt() throws SQLException {
        return EventTablesTestSupport.currentUtcMonthStart().plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC);
    }

    static int insert(Connection connection, UUID tenantId, UUID projectId, OffsetDateTime occurredAt,
                      Decision decision) throws SQLException {
        return insert(connection, UUID.randomUUID(), tenantId, projectId, occurredAt, decision);
    }

    static int insert(Connection connection, UUID decisionId, UUID tenantId, UUID projectId,
                      OffsetDateTime occurredAt, Decision decision) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO audit_decisions (decision_id, occurred_at, tenant_id, project_id, actor_id, "
                        + "correlation_id, heuristic_engine_version, audit_tier, tenant_config_snapshot, signals, "
                        + "outcome_status, outcome_action, outcome_score, outcome_confidence, latency_ms, "
                        + "decision_type) VALUES (?::uuid, ?::timestamptz, ?::uuid, ?::uuid, 'actor-1', "
                        + "?::uuid, '1.0.0', ?, ?::jsonb, ?::jsonb, ?, ?, ?::numeric, ?, 5, 'NORMAL')")) {
            statement.setString(1, decisionId.toString());
            statement.setString(2, occurredAt.toString());
            statement.setString(3, tenantId.toString());
            statement.setString(4, projectId.toString());
            statement.setString(5, UUID.randomUUID().toString());
            statement.setString(6, decision.tier());
            statement.setString(7, decision.snapshot());
            statement.setString(8, decision.signals());
            statement.setString(9, decision.status());
            statement.setString(10, decision.action());
            statement.setString(11, decision.score());
            statement.setString(12, decision.confidence());
            return statement.executeUpdate();
        }
    }
}