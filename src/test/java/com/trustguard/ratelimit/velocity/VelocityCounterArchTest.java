package com.trustguard.ratelimit.velocity;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import io.micrometer.core.instrument.MeterRegistry;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static org.assertj.core.api.Assertions.assertThat;

class VelocityCounterArchTest {

    private static final String BASE_PACKAGE = "com.trustguard";
    private static final String RATELIMIT_PACKAGE = "com.trustguard.ratelimit..";
    private static final String IN_MEMORY_CLASS = "com.trustguard.ratelimit.velocity.InMemoryVelocityCounter";
    private static final String LOCKS_PACKAGE = "java.util.concurrent.locks..";
    private static final String SOURCE_ROOT = "src/main/java/com/trustguard/ratelimit";
    private static final int MIN_SOURCE_FILES = 5;
    private static final Pattern SYNCHRONIZED_BLOCK = Pattern.compile("synchronized\\s*\\(");

    private static final JavaClasses MAIN_CLASSES = new ClassFileImporter()
            .withImportOption(new ImportOption.DoNotIncludeTests())
            .importPackages(BASE_PACKAGE);

    @Test
    void nobodyOutsideTheRatelimitModuleDependsOnTheInMemoryCounter() {
        ArchRule rule = noClasses()
                .that().resideOutsideOfPackage(RATELIMIT_PACKAGE)
                .should().dependOnClassesThat().haveFullyQualifiedName(IN_MEMORY_CLASS)
                .because("Other modules must use the VelocityCounter interface so the backend stays swappable.");

        rule.check(MAIN_CLASSES);
    }

    @Test
    void ratelimitModuleUsesNoLocks() {
        ArchRule rule = noClasses()
                .that().resideInAPackage(RATELIMIT_PACKAGE)
                .should().dependOnClassesThat().resideInAnyPackage(LOCKS_PACKAGE)
                .because("The velocity counter is lock-free (Ruling 217).");

        rule.check(MAIN_CLASSES);
    }

    @Test
    void ratelimitModuleDeclaresNoSynchronizedMethods() {
        ArchRule rule = noMethods()
                .that().areDeclaredInClassesThat().resideInAPackage(RATELIMIT_PACKAGE)
                .should().haveModifier(JavaModifier.SYNCHRONIZED)
                .because("The velocity counter is lock-free (Ruling 217).");

        rule.check(MAIN_CLASSES);
    }

    @Test
    void ratelimitSourcesContainNoSynchronizedBlock() throws IOException {
        Path root = Path.of(System.getProperty("basedir", ".")).resolve(SOURCE_ROOT);
        assertThat(root).as("source root must exist or this scan proves nothing").isDirectory();

        try (Stream<Path> files = Files.walk(root)) {
            List<Path> sources = files.filter(path -> path.toString().endsWith(".java")).toList();
            assertThat(sources).hasSizeGreaterThanOrEqualTo(MIN_SOURCE_FILES);

            List<Path> offenders = sources.stream()
                    .filter(VelocityCounterArchTest::containsSynchronizedBlock)
                    .toList();
            assertThat(offenders).isEmpty();
        }
    }

    @Test
    void beanMethodReturnsTheInterfaceNotTheImplementation() throws NoSuchMethodException {
        var method = VelocityCounterConfig.class.getDeclaredMethod(
                "velocityCounter", VelocityProperties.class, MeterRegistry.class);

        assertThat(method.getReturnType()).isEqualTo(VelocityCounter.class);
    }

    private static boolean containsSynchronizedBlock(Path path) {
        try {
            return SYNCHRONIZED_BLOCK.matcher(Files.readString(path, StandardCharsets.UTF_8)).find();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}