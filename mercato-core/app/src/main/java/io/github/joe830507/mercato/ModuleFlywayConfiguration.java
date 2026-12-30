package io.github.joe830507.mercato;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.boot.sql.init.dependency.DatabaseInitializationDependencyConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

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
    static final String ROOT_MIGRATION_RESOURCE_PATTERN = "classpath*:db/migration/*";
    static final String PLURAL_MIGRATION_RESOURCE_PATTERN = "classpath*:db/migrations/**";

    private static final Pattern MIGRATION_FILE_PATH = Pattern.compile(".*/db/migration/([^/]+)/([^/]+)$");
    private static final Pattern ROOT_MIGRATION_FILE_PATH = Pattern.compile(".*/db/migration/([^/]+)$");
    private static final Pattern PLURAL_MIGRATION_FILE_PATH = Pattern.compile(".*/db/migrations/(?:.+/)?([^/]+)$");
    private static final Pattern VALID_MODULE_NAME = Pattern.compile("^[a-z][a-z0-9_]*$");
    private static final Pattern VALID_MIGRATION_FILENAME = Pattern.compile("^(?:V\\d+(?:[._]\\d+)*|R)__.+\\.sql$");

    @Bean
    FlywayMigrationInitializer moduleFlywayMigrationInitializer(
            DataSource dataSource,
            ResourcePatternResolver resourcePatternResolver
    ) {
        List<String> modules = discoverMigrationModules(resourcePatternResolver);
        DataSource migrationDataSource = migrationDataSource(dataSource);
        Flyway primaryFlyway = configureModuleFlyway(migrationDataSource, modules.getFirst());
        return new FlywayMigrationInitializer(
                primaryFlyway, ignored -> migrateAllModules(migrationDataSource, modules));
    }

    /**
     * Same database and user as the pool, but plain connections without its driver properties: a migration may
     * run, or wait for another instance's migration, for longer than the pool's {@code socketTimeout} allows.
     */
    private static DataSource migrationDataSource(DataSource pool) {
        SimpleDriverDataSource dataSource =
                DataSourceBuilder.derivedFrom(pool).type(SimpleDriverDataSource.class).build();
        Properties properties = new Properties();
        properties.setProperty("tcpKeepAlive", "true");
        // Seconds. Covers only connecting, so that startup fails instead of hanging if nothing answers.
        properties.setProperty("loginTimeout", "10");
        dataSource.setConnectionProperties(properties);
        return dataSource;
    }

    public static boolean isValidMigrationFilename(String fileName) {
        return fileName != null && VALID_MIGRATION_FILENAME.matcher(fileName).matches();
    }

    public static boolean hasValidMigrationForModule(ResourcePatternResolver resolver, String module) throws IOException {
        String pattern = "classpath*:db/migration/" + module + "/*";
        for (Resource resource : resolver.getResources(pattern)) {
            String location = extractLocation(resource);
            if (isDirectoryResource(resource, location)) {
                continue;
            }
            Matcher matcher = MIGRATION_FILE_PATH.matcher(location);
            if (!matcher.matches() || !module.equals(matcher.group(1))) {
                continue;
            }
            String fileName = matcher.group(2);
            if (fileName.startsWith(".")) {
                continue;
            }
            if (isValidMigrationFilename(fileName)) {
                return true;
            }
        }
        return false;
    }

    static List<String> discoverMigrationModules() {
        return discoverMigrationModules(new PathMatchingResourcePatternResolver());
    }

    static List<String> discoverMigrationModules(ResourcePatternResolver resolver) {
        rejectPluralMigrationsDirectory(resolver);
        rejectRootMigrationFiles(resolver);

        Resource[] resources = resolveResources(resolver, MIGRATION_RESOURCE_PATTERN);

        Set<String> modules = new TreeSet<>();
        for (Resource resource : resources) {
            String location = extractLocation(resource);
            if (isDirectoryResource(resource, location)) {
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
            if (!isValidMigrationFilename(fileName)) {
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

    private static void rejectPluralMigrationsDirectory(ResourcePatternResolver resolver) {
        for (Resource resource : resolveResources(resolver, PLURAL_MIGRATION_RESOURCE_PATTERN)) {
            String location = extractLocation(resource);
            if (isDirectoryResource(resource, location)) {
                continue;
            }
            Matcher matcher = PLURAL_MIGRATION_FILE_PATH.matcher(location);
            if (!matcher.matches()) {
                continue;
            }
            String fileName = matcher.group(1);
            if (fileName.startsWith(".")) {
                continue;
            }
            throw new IllegalStateException(
                    "Misplaced Flyway migration resource under plural 'db/migrations/' directory; "
                            + "use 'db/migration/<module>/' instead: " + location
            );
        }
    }

    private static void rejectRootMigrationFiles(ResourcePatternResolver resolver) {
        for (Resource resource : resolveResources(resolver, ROOT_MIGRATION_RESOURCE_PATTERN)) {
            String location = extractLocation(resource);
            if (isDirectoryResource(resource, location)) {
                continue;
            }
            Matcher matcher = ROOT_MIGRATION_FILE_PATH.matcher(location);
            if (!matcher.matches()) {
                continue;
            }
            String fileName = matcher.group(1);
            if (fileName.startsWith(".")) {
                continue;
            }
            throw new IllegalStateException(
                    "Misplaced Flyway migration file '" + fileName + "' directly under 'db/migration/' root; "
                            + "use 'db/migration/<module>/' instead: " + location
            );
        }
    }

    private static Resource[] resolveResources(ResourcePatternResolver resolver, String pattern) {
        try {
            return resolver.getResources(pattern);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to scan module Flyway migrations: " + pattern, ex);
        }
    }

    private static boolean isDirectoryResource(Resource resource, String location) {
        if (location.endsWith("/")) {
            return true;
        }
        if (resource.isFile()) {
            try {
                return resource.getFile().isDirectory();
            } catch (IOException ignored) {
                return false;
            }
        }
        return false;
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
