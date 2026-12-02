package com.trustguard.infrastructure.db;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Ruling 145: V15 writes the password inside single quotes and Flyway substitutes the placeholder there. The login
 * with a generated-style password proves that the placeholder reaches the role, and the login with the literal
 * placeholder text must fail, which is what an unsubstituted placeholder would have allowed. The password is never
 * part of an assertion message.
 */
class PlatformRolePasswordIntegrationTest {

    private static final String PLATFORM_USER = "trustguard_platform";
    private static final String GENERATED_PASSWORD = "Ab1-Cd2_Ef3.Gh4~Ij5+Kl6=";
    private static final String LITERAL_PLACEHOLDER = "${trustguardPlatformPassword}";
    private static final String OTHER_PASSWORD = "test-only-not-for-production";
    private static final String APP_PASSWORD = "trustguard_app_dev";
    private static final String INVALID_PASSWORD = "28P01";

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("trustguard_platform_password")
            .withUsername("trustguard")
            .withPassword("trustguard");

    static {
        POSTGRES.start();
        Flyway.configure().dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .placeholders(Map.of("trustguardAppPassword", APP_PASSWORD,
                        "trustguardAuthResolverPassword", OTHER_PASSWORD,
                        "trustguardPlatformPassword", GENERATED_PASSWORD))
                .load().migrate();
    }

    private static void assertLoginRejected(String password) {
        assertThatThrownBy(() -> DriverManager.getConnection(POSTGRES.getJdbcUrl(), PLATFORM_USER, password).close())
                .isInstanceOfSatisfying(SQLException.class,
                        ex -> assertThat(ex.getSQLState()).isEqualTo(INVALID_PASSWORD));
    }

    @Test
    @DisplayName("the placeholder reaches the role: the configured password logs in as the platform role")
    void thePlaceholderReachesTheRole() throws SQLException {
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), PLATFORM_USER,
                GENERATED_PASSWORD);
             Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery("SELECT current_user")) {
            assertThat(result.next()).isTrue();
            assertThat(result.getString(1)).isEqualTo(PLATFORM_USER);
        }
    }

    @Test
    @DisplayName("the literal placeholder text is not the password")
    void theLiteralPlaceholderTextIsNotThePassword() {
        assertLoginRejected(LITERAL_PLACEHOLDER);
    }

    @Test
    @DisplayName("the role does not accept a different password")
    void anotherPasswordIsRejected() {
        assertLoginRejected(OTHER_PASSWORD);
    }
}