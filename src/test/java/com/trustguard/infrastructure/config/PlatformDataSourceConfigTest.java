package com.trustguard.infrastructure.config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.trustguard.infrastructure.messaging.OutboxPollerRepository;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-011a AC 3 and 6 (Rulings 2, 103, 138, 139 and 140). The password gate is tested with a context runner. The
 * rest runs in a full Spring context with its own PostgreSQL container: the platform pool really connects as
 * trustguard_platform, it is not primary, and no JdbcTemplate or extra transaction manager is created.
 */
@SpringBootTest
@Testcontainers
class PlatformDataSourceConfigTest {

    private static final String PLATFORM_BEAN = "platformDataSource";
    private static final String PASSWORD_PROPERTY = "trustguard.platform.datasource.password";
    private static final String TEST_PASSWORD = "test-only-not-for-production";
    private static final String APP_PASSWORD = "trustguard_app_dev";
    private static final String HMAC_SIGNING_KEY = "integration-test-hmac-signing-key";
    private static final String ADMIN_JWT_SECRET = "dGVzdC1vbmx5LWFkbWluLWp3dC1zZWNyZXQtMzItYnl0ZXM=";
    private static final String APPLICATION_PACKAGE = "com.trustguard.";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16")
            .withDatabaseName("trustguard_platform_config")
            .withUsername("trustguard")
            .withPassword("trustguard");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
        registry.add("spring.flyway.placeholders.trustguardAppPassword", () -> APP_PASSWORD);
        registry.add("spring.flyway.placeholders.trustguardAuthResolverPassword", () -> TEST_PASSWORD);

        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add("trustguard.auth-resolver.datasource.jdbc-url", POSTGRES::getJdbcUrl);
        registry.add("trustguard.auth-resolver.datasource.username", POSTGRES::getUsername);
        registry.add("trustguard.auth-resolver.datasource.password", POSTGRES::getPassword);
        registry.add("trustguard.auth-resolver.datasource.minimum-idle", () -> "1");
        registry.add("trustguard.auth-resolver.datasource.maximum-pool-size", () -> "2");
        registry.add("trustguard.auth-resolver.datasource.pool-name", () -> "test-platform-config-resolver-pool");

        registry.add("trustguard.security.hmac-signing-key", () -> HMAC_SIGNING_KEY);
        registry.add("trustguard.admin.jwt-secret", () -> ADMIN_JWT_SECRET);
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");

        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> "1");
        registry.add("spring.rabbitmq.host", () -> "127.0.0.1");
        registry.add("spring.rabbitmq.port", () -> "1");
    }

    @Autowired
    private ApplicationContext context;

    // ---------- the password gate (Ruling 2) ----------

    @Test
    @DisplayName("a missing password stops startup and the message names the property")
    void aMissingPasswordStopsStartup() {
        new ApplicationContextRunner().withUserConfiguration(PlatformDataSourceConfig.class).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(PASSWORD_PROPERTY);
        });
    }

    @Test
    @DisplayName("a blank password stops startup without echoing it")
    void aBlankPasswordStopsStartup() {
        new ApplicationContextRunner().withUserConfiguration(PlatformDataSourceConfig.class)
                .withPropertyValues(PASSWORD_PROPERTY + "= ").run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining(PASSWORD_PROPERTY);
                });
    }

    @ParameterizedTest(name = "[{index}]")
    @ValueSource(strings = {"ab'cd", "ab\"cd", "ab\\cd", "ab;cd", "ab$cd", "ab cd", "ab\tcd"})
    @DisplayName("a password with a quote, backslash, semicolon, dollar, space or control character stops startup")
    void anUnsafePasswordStopsStartup(String unsafe) {
        new ApplicationContextRunner().withUserConfiguration(PlatformDataSourceConfig.class)
                .withPropertyValues(PASSWORD_PROPERTY + "=" + unsafe).run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx).getFailure().rootCause().isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining(PASSWORD_PROPERTY)
                            .hasMessageNotContaining(unsafe);
                });
    }

    @Test
    @DisplayName("with a password the configuration starts, registers OutboxProperties and the lazy pool")
    void aPasswordStartsTheConfiguration() {
        new ApplicationContextRunner().withUserConfiguration(PlatformDataSourceConfig.class)
                .withPropertyValues(PASSWORD_PROPERTY + "=" + TEST_PASSWORD).run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasBean(PLATFORM_BEAN);
                    assertThat(ctx.getBeansOfType(com.trustguard.infrastructure.messaging.OutboxProperties.class))
                            .hasSize(1);
                });
    }

    // ---------- the full context ----------

    @Test
    @DisplayName("the platform pool is not primary and the unqualified DataSource is a different pool")
    void thePlatformPoolIsNotPrimary() {
        ConfigurableListableBeanFactory beanFactory = ((ConfigurableApplicationContext) context).getBeanFactory();

        assertThat(beanFactory.getBeanDefinition(PLATFORM_BEAN).isPrimary()).isFalse();
        assertThat(context.getBean(DataSource.class)).isNotSameAs(context.getBean(PLATFORM_BEAN));
    }

    @Test
    @DisplayName("the platform pool logs in as trustguard_platform, so the placeholder and the password agree")
    void thePlatformPoolConnectsAsThePlatformRole() {
        DataSource platform = (DataSource) context.getBean(PLATFORM_BEAN);

        assertThat(new JdbcTemplate(platform).queryForObject("SELECT current_user", String.class))
                .isEqualTo("trustguard_platform");
    }

    @Test
    @DisplayName("the only JdbcTemplate bean is authResolverJdbcTemplate (Ruling 103)")
    void noJdbcTemplateBeanIsAdded() {
        assertThat(context.getBeansOfType(JdbcTemplate.class).keySet()).containsExactly("authResolverJdbcTemplate");
    }

    @Test
    @DisplayName("there is exactly one PlatformTransactionManager and it is not a DataSourceTransactionManager")
    void noTransactionManagerBeanIsAdded() {
        Map<String, PlatformTransactionManager> managers = context.getBeansOfType(PlatformTransactionManager.class);

        assertThat(managers).as("transaction managers: " + managers.keySet()).hasSize(1);
        assertThat(managers.values().iterator().next()).isNotInstanceOf(DataSourceTransactionManager.class);
    }

    @Test
    @DisplayName("only application beans depend on the platform pool, and that is the outbox poller repository")
    void onlyTheRepositoryDependsOnThePlatformPool() {
        ConfigurableListableBeanFactory beanFactory = ((ConfigurableApplicationContext) context).getBeanFactory();
        String[] all = beanFactory.getDependentBeans(PLATFORM_BEAN);
        List<String> applicationBeans = new ArrayList<>();
        for (String name : all) {
            Class<?> type = beanFactory.getType(name);
            if (type != null && type.getName().startsWith(APPLICATION_PACKAGE)) {
                applicationBeans.add(name);
            }
        }

        assertThat(applicationBeans).as("unfiltered dependents: " + Arrays.toString(all))
                .containsExactly("outboxPollerRepository");
        assertThat(context.getBeansOfType(OutboxPollerRepository.class)).hasSize(1);
    }
}