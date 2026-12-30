package com.trustguard.architecture;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import com.trustguard.risk.repository.ActorStateKeys;
import com.trustguard.risk.repository.PostgresActorStateRepository;
import com.trustguard.risk.repository.RedisActorStateRepository;
import com.trustguard.shared.domain.TenantId;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-013a AC 8 (Rulings 180 and 187): the key rules of the risk module. The module graph itself is
 * ModuleDependencyTest. Enforcement of "only ActorStateKeys builds keys" is structural, not complete: static
 * analysis cannot prove it. The rules are (a) only RedisActorStateRepository uses the Redis template, (b) every
 * public method of ActorStateKeys and of RedisActorStateRepository takes the tenant first, so no raw key can enter
 * the API, (c) the repository depends on ActorStateKeys. The source scan is a smoke check only: it looks for the
 * two key segments in the risk sources and assumes the working directory is the project root, taken from the
 * basedir system property (set by Surefire) or the current directory. It fails if the directory is missing.
 *
 * <p>B-013b AC 9 and Ruling 204 add two rules, the existing ones are unchanged: every public method of
 * PostgresActorStateRepository takes the tenant first, and only PostgresActorStateRepository uses a JdbcTemplate in
 * the risk module.
 */
class RiskModuleArchitectureTest {

    private static final String RISK_SOURCES = "src/main/java/com/trustguard/risk";
    private static final String KEYS_FILE = "ActorStateKeys.java";
    private static final List<String> KEY_SEGMENTS = List.of(":actor:", ":lock:");

    private final JavaClasses mainClasses = new ClassFileImporter()
            .withImportOption(new ImportOption.DoNotIncludeTests()).importPackages("com.trustguard");

    private static final ArchCondition<JavaMethod> TENANT_FIRST =
            new ArchCondition<>("have TenantId as the first parameter") {
                @Override
                public void check(JavaMethod method, ConditionEvents events) {
                    List<JavaClass> parameters = method.getRawParameterTypes();
                    if (parameters.isEmpty() || !parameters.get(0).isEquivalentTo(TenantId.class)) {
                        events.add(SimpleConditionEvent.violated(method,
                                method.getFullName() + " must take TenantId as its first parameter (Ruling 180)"));
                    }
                }
            };

    @Test
    void every_public_method_of_actor_state_keys_takes_the_tenant_first() {
        methods().that().areDeclaredIn(ActorStateKeys.class).and().arePublic().should(TENANT_FIRST)
                .check(mainClasses);
    }

    @Test
    void every_public_method_of_the_actor_state_repository_takes_the_tenant_first() {
        methods().that().areDeclaredIn(RedisActorStateRepository.class).and().arePublic().should(TENANT_FIRST)
                .check(mainClasses);
    }

    @Test
    void the_actor_state_repository_depends_on_actor_state_keys() {
        classes().that().haveFullyQualifiedName(RedisActorStateRepository.class.getName())
                .should().dependOnClassesThat().haveFullyQualifiedName(ActorStateKeys.class.getName())
                .check(mainClasses);
    }

    @Test
    void only_the_actor_state_repository_uses_the_redis_template_in_the_risk_module() {
        noClasses().that().resideInAPackage("com.trustguard.risk..")
                .and().doNotHaveFullyQualifiedName(RedisActorStateRepository.class.getName())
                .should().dependOnClassesThat().areAssignableTo(StringRedisTemplate.class)
                .check(mainClasses);
    }

    @Test
    void every_public_method_of_the_postgres_actor_state_repository_takes_the_tenant_first() {
        methods().that().areDeclaredIn(PostgresActorStateRepository.class).and().arePublic().should(TENANT_FIRST)
                .check(mainClasses);
    }

    @Test
    void only_the_postgres_actor_state_repository_uses_a_jdbc_template_in_the_risk_module() {
        noClasses().that().resideInAPackage("com.trustguard.risk..")
                .and().doNotHaveFullyQualifiedName(PostgresActorStateRepository.class.getName())
                .should().dependOnClassesThat().areAssignableTo(JdbcTemplate.class)
                .check(mainClasses);
    }

    @Test
    void smoke_check_no_source_in_the_risk_module_except_actor_state_keys_contains_a_key_segment()
            throws IOException {
        Path root = Path.of(System.getProperty("basedir", "."), RISK_SOURCES);
        assertThat(Files.isDirectory(root)).as("the risk sources were found at " + root).isTrue();
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                if (file.getFileName().toString().equals(KEYS_FILE)) {
                    continue;
                }
                String text = Files.readString(file);
                for (String segment : KEY_SEGMENTS) {
                    if (text.contains(segment)) {
                        offenders.add(file + " contains " + segment);
                    }
                }
            }
        }

        assertThat(offenders).isEmpty();
    }
}
