package com.trustguard.infrastructure.db;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.Test;

import static com.trustguard.infrastructure.db.EventTablesTestSupport.adminConnection;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** B-012 AC 8 (amended): Flyway reports 18 migrations on a clean database and none failed. */
class FlywayHistoryIntegrationTest {

    private static int single(String sql) throws SQLException {
        try (Connection admin = adminConnection(); Statement statement = admin.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getInt(1);
        }
    }

    @Test
    void eighteen_migrations_were_applied_and_none_failed() throws SQLException {
        assertEquals(18, single("SELECT count(*) FROM flyway_schema_history WHERE version IS NOT NULL"));
        assertEquals(0, single("SELECT count(*) FROM flyway_schema_history WHERE success = false"));
    }

    @Test
    void the_new_migrations_are_the_last_three_in_order() throws SQLException {
        assertEquals(18, single("SELECT max(version::int) FROM flyway_schema_history"));
        assertTrue(single("SELECT count(*) FROM flyway_schema_history WHERE version IN ('16', '17', '18')") == 3);
    }
}