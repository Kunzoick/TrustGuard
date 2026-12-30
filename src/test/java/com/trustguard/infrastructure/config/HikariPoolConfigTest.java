package com.trustguard.infrastructure.config;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-013b AC 10 (Rule 8.8): the Hikari pool values of the application role are in application.yml. The file is
 * parsed as it is; no Spring context and no database are needed.
 */
class HikariPoolConfigTest {

    private static final String PREFIX = "spring.datasource.hikari.";
    private static final Map<String, String> RULE_8_8 = Map.of(
            "maximum-pool-size", "20",
            "minimum-idle", "5",
            "connection-timeout", "3000",
            "idle-timeout", "600000",
            "max-lifetime", "1800000",
            "leak-detection-threshold", "5000");

    @Test
    void application_yml_holds_the_six_rule_8_8_values_for_the_application_pool() throws IOException {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("application", new ClassPathResource("application.yml"));
        assertThat(sources).isNotEmpty();
        PropertySource<?> source = sources.get(0);

        for (Map.Entry<String, String> expected : RULE_8_8.entrySet()) {
            assertThat(String.valueOf(source.getProperty(PREFIX + expected.getKey())))
                    .as(PREFIX + expected.getKey()).isEqualTo(expected.getValue());
        }
    }
}
