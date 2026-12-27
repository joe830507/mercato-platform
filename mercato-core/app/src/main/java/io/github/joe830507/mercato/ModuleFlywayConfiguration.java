package io.github.joe830507.mercato;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
import org.springframework.boot.sql.init.dependency.DatabaseInitializationDependencyConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;

/**
 * Dynamically discovers and executes independent Flyway migrations for each domain module schema
 * (Schema-per-Module). Any module providing migrations under {@code classpath*:db/migration/<module>/*}
 * automatically gets its own {@code mercato_<module>} schema and {@code flyway_schema_history}.
 *
 * Scans all non-hidden files under {@code db/migration/<module>/} and enables Flyway's
 * {@code validateMigrationNaming(true)} so mistyped migration filenames (such as
 * {@code v1__init.sql} or {@code V2_single_underscore.sql}) fail fast instead of being silently skipped.
 *
 * Exposes a Spring Boot {@link FlywayMigrationInitializer} bean together with
 * {@link DatabaseInitializationDependencyConfigurer} so Spring Boot's
 * {@code FlywayMigrationInitializerDatabaseInitializerDetector} guarantees all schema migrations
 * finish before JPA {@code EntityManagerFactory} or any {@code @DependsOnDatabaseInitialization}
 * beans initialize.
 */
@Configuration(proxyBeanMethods = false)
@Import(DatabaseInitializationDependencyConfigurer.class)
@ConditionalOnProperty(name = "mercato.flyway.enabled", havingValue = "true", matchIfMissing = true)
public class ModuleFlywayConfiguration {

    public static final List<String> BASELINE_DOMAIN_MODULES = List.of(
            "iam",
            "catalog",
            "search",
            "cart",
            "inventory",
            "ordering",
            "payment"
    );

    static final String MIGRATION_RESOURCE_PATTERN = "classpath*:db/migration/*/*";

    private static final Pattern MIGRATION_FILE_PATH = Pattern.compile(".*/db/migration/([^/]+)/([^/]+)$");
    private static final Pattern VALID_MODULE_NAME = Pattern.compile("^[a-z][a-z0-9_]*$");
    private static final Pattern VALID_MIGRATION_FILENAME = Pattern.compile("^(?:V\\d+(?:\\.\\d+)*|R)__.+\\.sql$");

    @Bean
    FlywayMigrationInitializer moduleFlywayMigrationInitializer(
            DataSource dataSource,
            ResourcePatternResolver resourcePatternResolver
    ) {
        List<String> modules = discoverMigrationModules(resourcePatternResolver);
        Flyway primaryFlyway = configureModuleFlyway(dataSource, modules.getFirst());
        return new FlywayMigrationInitializer(primaryFlyway, ignored -> migrateAllModules(dataSource, modules));
    }

    static List<String> discoverMigrationModules() {
        return discoverMigrationModules(new PathMatchingResourcePatternResolver());
    }

    static List<String> discoverMigrationModules(ResourcePatternResolver resolver) {
        Resource[] resources;
        try {
            resources = resolver.getResources(MIGRATION_RESOURCE_PATTERN);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to scan module Flyway migrations: " + MIGRATION_RESOURCE_PATTERN, ex);
        }

        Set<String> modules = new TreeSet<>();
        for (Resource resource : resources) {
            String location = extractLocation(resource);
            if (location.endsWith("/")) {
                continue;
            }
            Matcher matcher = MIGRATION_FILE_PATH.matcher(location);
            if (!matcher.matches()) {
                continue;
            }
            String moduleName = matcher.group(1);
            String fileName = matcher.group(2);
            if (fileName.startsWith(".")) {
                continue;
            }
            if (!VALID_MODULE_NAME.matcher(moduleName).matches()) {
                throw new IllegalStateException(
                        "Invalid Flyway migration module directory '" + moduleName
                                + "' (must match " + VALID_MODULE_NAME.pattern() + ") in " + location
                );
            }
            if (!VALID_MIGRATION_FILENAME.matcher(fileName).matches()) {
                throw new IllegalStateException(
                        "Invalid Flyway migration filename '" + fileName + "' in module '" + moduleName
                                + "' (expected V<version>__<description>.sql or R__<description>.sql): " + location
                );
            }
            modules.add(moduleName);
        }

        if (modules.isEmpty()) {
            throw new IllegalStateException(
                    "No module Flyway migrations discovered under " + MIGRATION_RESOURCE_PATTERN
            );
        }
        return List.copyOf(modules);
    }

    private static String extractLocation(Resource resource) {
        try {
            return resource.getURL().toString().replace('\\', '/');
        } catch (IOException ex) {
            String description = resource.getDescription();
            throw new UncheckedIOException("Failed to resolve URL for migration resource: " + description, ex);
        }
    }

    private void migrateAllModules(DataSource dataSource, List<String> modules) {
        for (String module : modules) {
            configureModuleFlyway(dataSource, module).migrate();
        }
    }

    Flyway configureModuleFlyway(DataSource dataSource, String module) {
        String schema = "mercato_" + module;
        return Flyway.configure()
                .dataSource(dataSource)
                .schemas(schema)
                .defaultSchema(schema)
                .createSchemas(true)
                .locations("classpath:db/migration/" + module)
                .table("flyway_schema_history")
                .validateMigrationNaming(true)
                .load();
    }
}
