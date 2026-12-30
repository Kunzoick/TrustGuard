package com.trustguard.risk;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import com.trustguard.risk.domain.ActorState;
import com.trustguard.shared.domain.ActorId;
import com.trustguard.shared.domain.ProjectId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.enums.Capability;
import com.trustguard.shared.enums.Environment;
import com.trustguard.tenant.context.TenantContext;
import com.trustguard.tenant.context.TenantContextHolder;

/**
 * Shared setup for the Spring-wired tests of the risk module (B-013b, Ruling 201). Plain SpringBootTest without a
 * classes attribute: Spring finds the application class by package, exactly as SignalsIntegrationTestBase does, so
 * this class names no application and no infrastructure class (ModuleDependencyTest analyzes tests too). The
 * container setup is copied from the signals base on purpose, so a risk test does not inherit signals fixtures.
 *
 * <p>The primary data source connects as trustguard_app, never as the superuser, so row level security is really
 * enforced (Ruling 202). The superuser template is for seeding and assertions only. Redis is the shared risk test
 * container; RabbitMQ points at a closed port.
 */
@SpringBootTest
public abstract class RiskIntegrationTestBase {

    protected static final String APP_ROLE = "trustguard_app";
    private static final String APP_ROLE_PASSWORD = "trustguard_app_dev";
    private static final String PLACEHOLDER_PASSWORD = "test-only-not-for-production";
    private static final String HMAC_SIGNING_KEY = "integration-test-hmac-signing-key";
    private static final String ADMIN_JWT_SECRET = "dGVzdC1vbmx5LWFkbWluLWp3dC1zZWNyZXQtMzItYnl0ZXM=";
    private static final String UNREACHABLE_HOST = "127.0.0.1";
    private static final String UNREACHABLE_PORT = "1";
    private static final String FAST_TIMEOUT = "500ms";
    private static final String REDIS_TIMEOUT = "5s";

    protected static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("trustguard_risk_test")
            .withUsername("trustguard")
            .withPassword("trustguard");

    /** Superuser template: fixtures and assertions only. It bypasses row level security. */
    protected static final JdbcTemplate SUPERUSER;

    private static final String REDIS_HOST;
    private static final int REDIS_PORT;

    static {
        POSTGRES.start();
        DriverManagerDataSource superuserSource = new DriverManagerDataSource();
        superuserSource.setUrl(POSTGRES.getJdbcUrl());
        superuserSource.setUsername(POSTGRES.getUsername());
        superuserSource.setPassword(POSTGRES.getPassword());
        SUPERUSER = new JdbcTemplate(superuserSource);
        // The shared Redis container starts here; its host and port are read once and the probe is destroyed.
        LettuceConnectionFactory probe = RiskRedisTestSupport.connectionFactory();
        REDIS_HOST = probe.getHostName();
        REDIS_PORT = probe.getPort();
        probe.destroy();
    }

    /** A seeded tenant and one of its projects. */
    protected record Seeded(TenantId tenantId, ProjectId projectId) {
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
        registry.add("spring.flyway.placeholders.trustguardAppPassword", () -> PLACEHOLDER_PASSWORD);
        registry.add("spring.flyway.placeholders.trustguardAuthResolverPassword", () -> PLACEHOLDER_PASSWORD);

        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> APP_ROLE);
        registry.add("spring.datasource.password", () -> APP_ROLE_PASSWORD);

        registry.add("trustguard.auth-resolver.datasource.jdbc-url", POSTGRES::getJdbcUrl);
        registry.add("trustguard.auth-resolver.datasource.username", POSTGRES::getUsername);
        registry.add("trustguard.auth-resolver.datasource.password", POSTGRES::getPassword);
        registry.add("trustguard.auth-resolver.datasource.minimum-idle", () -> "1");
        registry.add("trustguard.auth-resolver.datasource.maximum-pool-size", () -> "3");
        registry.add("trustguard.auth-resolver.datasource.pool-name", () -> "test-risk-auth-resolver-pool");

        registry.add("trustguard.security.hmac-signing-key", () -> HMAC_SIGNING_KEY);
        registry.add("trustguard.admin.jwt-secret", () -> ADMIN_JWT_SECRET);
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");

        registry.add("spring.data.redis.host", () -> REDIS_HOST);
        registry.add("spring.data.redis.port", () -> String.valueOf(REDIS_PORT));
        registry.add("spring.data.redis.connect-timeout", () -> REDIS_TIMEOUT);
        registry.add("spring.data.redis.timeout", () -> REDIS_TIMEOUT);
        registry.add("spring.rabbitmq.host", () -> UNREACHABLE_HOST);
        registry.add("spring.rabbitmq.port", () -> UNREACHABLE_PORT);
        registry.add("spring.rabbitmq.connection-timeout", () -> FAST_TIMEOUT);
    }

    /** The primary data source, which resolves to the trustguard_app connection. */
    @Autowired
    protected DataSource dataSource;

    @Autowired
    protected PlatformTransactionManager transactionManager;

    @AfterEach
    void clearTenantContext() {
        TenantContextHolder.clear();
    }

    /**
     * Seeds a new tenant with one project, as the superuser.
     *
     * @return the new tenant and project ids
     */
    protected static Seeded seed() {
        UUID tenant = UUID.randomUUID();
        UUID project = UUID.randomUUID();
        SUPERUSER.update("INSERT INTO tenants (id, name, category) VALUES (?, ?, ?)",
                tenant, "Risk Test Tenant", "GENERAL");
        SUPERUSER.update("INSERT INTO projects (id, tenant_id, name, environment) VALUES (?, ?, ?, ?)",
                project, tenant, "Risk Test Project", "PRODUCTION");
        return new Seeded(new TenantId(tenant.toString()), new ProjectId(project.toString()));
    }

    /**
     * Inserts an actor_state row as the superuser, bypassing row level security.
     *
     * @param tenant the tenant of the row
     * @param actor  the actor of the row
     * @param state  the state to store
     */
    protected static void insertRow(TenantId tenant, ActorId actor, ActorState state) {
        insertRowWithFlags(tenant, actor, state, "{" + String.join(",", state.suspicionFlags()) + "}");
    }

    /**
     * Inserts an actor_state row as the superuser with a PostgreSQL array literal for the flags.
     *
     * @param tenant       the tenant of the row
     * @param actor        the actor of the row
     * @param state        the state to store; its flags are not used
     * @param flagsLiteral the text[] literal, for example {a,b}
     */
    protected static void insertRowWithFlags(TenantId tenant, ActorId actor, ActorState state,
                                             String flagsLiteral) {
        SUPERUSER.update("INSERT INTO actor_state (tenant_id, actor_id, state_version, behavioral_trust, "
                        + "device_familiarity, velocity_1s, velocity_10s, velocity_1h, distinct_ip_7d, last_seen_at, "
                        + "suspicion_flags) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::text[])",
                UUID.fromString(tenant.value()), actor.value(), state.stateVersion(), state.behavioralTrust(),
                state.deviceFamiliarity(), state.velocity1s(), state.velocity10s(), state.velocity1h(),
                state.distinctIp7d(), OffsetDateTime.ofInstant(state.lastSeenAt(), ZoneOffset.UTC), flagsLiteral);
    }

    /**
     * Counts the actor_state rows of an actor, as the superuser.
     *
     * @param tenant the tenant
     * @param actor  the actor
     * @return the number of rows
     */
    protected static int countRows(TenantId tenant, ActorId actor) {
        return SUPERUSER.queryForObject("SELECT count(*) FROM actor_state WHERE tenant_id = ? AND actor_id = ?",
                Integer.class, UUID.fromString(tenant.value()), actor.value());
    }

    /**
     * A tenant context for a seeded tenant.
     *
     * @param seeded the tenant and project
     * @return the context
     */
    protected static TenantContext contextOf(Seeded seeded) {
        return new TenantContext(seeded.tenantId(), seeded.projectId(), "test-key-id", Environment.PRODUCTION,
                Set.of(Capability.CHECK), 1);
    }

    /**
     * Runs work in one transaction with the context in the holder and app.tenant_id set, like the RLS aspect does for
     * a service. The holder is cleared afterwards.
     *
     * @param context the tenant context
     * @param work    what to run inside the transaction
     * @param <T>     the result type
     * @return the work's result
     */
    protected <T> T inTenantTransaction(TenantContext context, Supplier<T> work) {
        JdbcTemplate app = new JdbcTemplate(dataSource);
        TenantContextHolder.set(context);
        try {
            return new TransactionTemplate(transactionManager).execute(status -> {
                app.queryForObject("SELECT set_config('app.tenant_id', ?, true)", String.class,
                        context.tenantId().value());
                return work.get();
            });
        } finally {
            TenantContextHolder.clear();
        }
    }
}
