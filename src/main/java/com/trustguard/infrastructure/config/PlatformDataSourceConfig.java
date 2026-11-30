package com.trustguard.infrastructure.config;

import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.trustguard.infrastructure.messaging.OutboxProperties;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * The dedicated pool of the platform role trustguard_platform (Rulings 127 and 138), used by platform jobs that
 * read and update the outbox of all tenants. It is deliberately NOT primary: the unqualified DataSource stays the
 * trustguard_app one. It creates no JdbcTemplate and no transaction manager (Rulings 103 and 138); only
 * OutboxPollerRepository builds those, privately, on top of this pool (Ruling 139).
 *
 * <p>The password has no default. A missing or blank password stops startup with an IllegalStateException that
 * names the property and never contains a value (Ruling 2). The check runs when the pool bean is created, not in
 * the constructor, so no constructor throws (SpotBugs CT_CONSTRUCTOR_THROW, Ruling 89). The pool is lazy
 * (initialization fail timeout -1, minimum idle 0) like the auth resolver pool, so a context that never uses it
 * opens no connection. The JDBC URL falls back to the primary data source URL.
 *
 * <p>The password must not contain a quote, backslash, semicolon, dollar sign, whitespace or control character,
 * because the same value is the Flyway placeholder of V15, which writes it inside single quotes (Ruling 145).
 *
 * <p>This class also registers {@link OutboxProperties}, the single registration (B-011b may move it).
 */
@Configuration
@EnableConfigurationProperties(OutboxProperties.class)
public class PlatformDataSourceConfig {

    private static final String PROPERTY_PASSWORD = "trustguard.platform.datasource.password";
    private static final String MESSAGE_PASSWORD_MISSING = PROPERTY_PASSWORD + " is missing or blank.";
    private static final String MESSAGE_PASSWORD_UNSAFE = PROPERTY_PASSWORD + " must not contain quotes, "
            + "backslashes, semicolons, dollar signs, whitespace or control characters.";
    private static final Pattern FORBIDDEN_PASSWORD_CHARACTER = Pattern.compile("['\"\\\\;$\\s\\p{Cntrl}]");
    private static final int NEVER_FAIL_AT_STARTUP = -1;

    private final String jdbcUrl;
    private final String username;
    private final String password;
    private final int minimumIdle;
    private final int maximumPoolSize;
    private final String poolName;

    /**
     * Creates the configuration. The password is checked when the pool is created.
     *
     * @param jdbcUrl         the JDBC URL, falling back to the primary data source URL
     * @param username        the platform role name
     * @param password        the platform role password
     * @param minimumIdle     minimum idle connections
     * @param maximumPoolSize maximum pool size
     * @param poolName        the pool name
     */
    public PlatformDataSourceConfig(
            @Value("${trustguard.platform.datasource.jdbc-url:${spring.datasource.url:"
                    + "jdbc:postgresql://localhost:5432/trustguard}}") String jdbcUrl,
            @Value("${trustguard.platform.datasource.username:trustguard_platform}") String username,
            @Value("${trustguard.platform.datasource.password:}") String password,
            @Value("${trustguard.platform.datasource.minimum-idle:0}") int minimumIdle,
            @Value("${trustguard.platform.datasource.maximum-pool-size:3}") int maximumPoolSize,
            @Value("${trustguard.platform.datasource.pool-name:platform-pool}") String poolName) {
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
        this.minimumIdle = minimumIdle;
        this.maximumPoolSize = maximumPoolSize;
        this.poolName = poolName;
    }

    /**
     * Builds the platform pool.
     *
     * @return the lazy platform pool
     * @throws IllegalStateException if the password is missing, blank or contains a forbidden character
     */
    @Bean(name = "platformDataSource")
    public DataSource platformDataSource() {
        requireUsablePassword();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(username);
        config.setPassword(password);
        config.setMinimumIdle(minimumIdle);
        config.setMaximumPoolSize(maximumPoolSize);
        config.setPoolName(poolName);
        config.setInitializationFailTimeout(NEVER_FAIL_AT_STARTUP);
        return new HikariDataSource(config);
    }

    private void requireUsablePassword() {
        if (password == null || password.isBlank()) {
            throw new IllegalStateException(MESSAGE_PASSWORD_MISSING);
        }
        if (FORBIDDEN_PASSWORD_CHARACTER.matcher(password).find()) {
            throw new IllegalStateException(MESSAGE_PASSWORD_UNSAFE);
        }
    }
}