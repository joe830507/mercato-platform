package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;
import org.springframework.core.io.support.ResourcePatternResolver;

class ModuleFlywayDiscoveryTest {

    @Test
    void discoversEighthModuleAndRepeatableAndUnderscoreVersionMigrationsInDeterministicOrder() throws Exception {
        ResourcePatternResolver syntheticResolver = stubResolver(
                new UrlResource(URI.create("file:///virtual/db/migration/promotion/V1__init_schema.sql")),
                new UrlResource(URI.create("file:///virtual/db/migration/promotion/R__refresh_views.sql")),
                new UrlResource(URI.create("file:///virtual/db/migration/cart/V1__init_schema.sql")),
                new UrlResource(URI.create("file:///virtual/db/migration/cart/V2.1__add_items.sql")),
                new UrlResource(URI.create("file:///virtual/db/migration/cart/V2_1__add_column.sql"))
        );

        List<String> modules = ModuleFlywayConfiguration.discoverMigrationModules(syntheticResolver);

        assertThat(modules).containsExactly("cart", "promotion");
    }

    @Test
    void allowsModuleWithOnlyRepeatableMigrationInDiscoveryAndArchitectureCheck() throws Exception {
        ResourcePatternResolver repeatableOnlyResolver = stubResolver(
                new UrlResource(URI.create("file:///virtual/db/migration/reporting/R__seed_view.sql"))
        );

        List<String> modules = ModuleFlywayConfiguration.discoverMigrationModules(repeatableOnlyResolver);

        assertThat(modules).containsExactly("reporting");
        assertThat(ModuleFlywayConfiguration.hasValidMigrationForModule(repeatableOnlyResolver, "reporting")).isTrue();
        assertThat(ModuleFlywayConfiguration.hasValidMigrationForModule(repeatableOnlyResolver, "other")).isFalse();
    }

    @Test
    void ignoresModuleDirectoryEntriesInBothFilesystemAndNestedJarLayouts(@TempDir Path tempDir) throws Exception {
        Path iamDir = Files.createDirectories(tempDir.resolve("db/migration/iam"));
        Path iamMigration = Files.writeString(iamDir.resolve("V1__init_schema.sql"), "SELECT 1;");

        Resource nestedJarDirEntry = syntheticUrlResource("jar:nested:/app/mercato-app.jar/!BOOT-INF/classes/!/db/migration/iam/");
        Resource nestedJarMigrationEntry = syntheticUrlResource("jar:nested:/app/mercato-app.jar/!BOOT-INF/classes/!/db/migration/iam/V1__init_schema.sql");

        ResourcePatternResolver filesystemResolver = stubResolver(
                new FileSystemResource(iamDir),
                new FileSystemResource(iamMigration)
        );
        ResourcePatternResolver nestedJarResolver = stubResolver(
                nestedJarDirEntry,
                nestedJarMigrationEntry
        );

        assertThat(ModuleFlywayConfiguration.discoverMigrationModules(filesystemResolver)).containsExactly("iam");
        assertThat(ModuleFlywayConfiguration.discoverMigrationModules(nestedJarResolver)).containsExactly("iam");
    }

    @Test
    void rejectsDirectFileUnderDbMigrationRootLoudly() throws Exception {
        ResourcePatternResolver strayRootResolver = stubResolver(
                new UrlResource(URI.create("file:///virtual/db/migration/V1__stray.sql")),
                new UrlResource(URI.create("file:///virtual/db/migration/cart/V1__init_schema.sql"))
        );

        assertThatThrownBy(() -> ModuleFlywayConfiguration.discoverMigrationModules(strayRootResolver))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("V1__stray.sql")
                .hasMessageContaining("db/migration/")
                .hasMessageContaining("db/migration/<module>/");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "file:///virtual/db/migrations/ordering/V1__wrong_dir.sql",
            "file:///virtual/db/migrations/V1__wrong_dir.sql"
    })
    void rejectsMisspelledPluralDbMigrationsDirectoryLoudly(String wrongPath) throws Exception {
        ResourcePatternResolver pluralDirResolver = stubResolver(
                new UrlResource(URI.create(wrongPath)),
                new UrlResource(URI.create("file:///virtual/db/migration/ordering/V1__init_schema.sql"))
        );

        assertThatThrownBy(() -> ModuleFlywayConfiguration.discoverMigrationModules(pluralDirResolver))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("db/migrations/")
                .hasMessageContaining("db/migration/<module>/");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "v1__init_schema.sql",
            "v2_1__bad.sql",
            "V2_single_underscore.sql",
            "V2__",
            "V2__.sql",
            "V2__bad",
            "V2..1__bad.sql",
            "V2__bad.txt",
            "V_1__bad.sql",
            "V2.__bad.sql",
            "migration.sql",
            "V1__missing_extension.txt"
    })
    void rejectsMistypedMigrationFilenameLoudly(String badFilename) throws Exception {
        ResourcePatternResolver badFileResolver = stubResolver(
                new UrlResource(URI.create("file:///virtual/db/migration/cart/" + badFilename))
        );

        assertThatThrownBy(() -> ModuleFlywayConfiguration.discoverMigrationModules(badFileResolver))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Invalid Flyway migration filename '" + badFilename + "'")
                .hasMessageContaining("module 'cart'");
    }

    @Test
    void rejectsInvalidModuleDirectoryName() throws Exception {
        ResourcePatternResolver invalidResolver = stubResolver(
                new UrlResource(URI.create("file:///virtual/db/migration/Bad-Module/V1__init_schema.sql"))
        );

        assertThatThrownBy(() -> ModuleFlywayConfiguration.discoverMigrationModules(invalidResolver))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Invalid Flyway migration module directory 'Bad-Module'");
    }

    @Test
    void failsFastWhenNoMigrationsFound() {
        ResourcePatternResolver emptyResolver = stubResolver();

        assertThatThrownBy(() -> ModuleFlywayConfiguration.discoverMigrationModules(emptyResolver))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No module Flyway migrations discovered");
    }

    @Test
    void flywayConfigurationEnablesStrictMigrationNamingValidation() {
        ModuleFlywayConfiguration config = new ModuleFlywayConfiguration();
        Flyway flyway = config.configureModuleFlyway(null, "cart");

        assertThat(flyway.getConfiguration().isValidateMigrationNaming()).isTrue();
        assertThat(flyway.getConfiguration().getDefaultSchema()).isEqualTo("mercato_cart");
    }

    private static final URLStreamHandler NOOP_URL_STREAM_HANDLER = new URLStreamHandler() {
        @Override
        protected URLConnection openConnection(URL url) {
            throw new UnsupportedOperationException();
        }
    };

    private static Resource syntheticUrlResource(String urlString) throws Exception {
        URL url = URL.of(URI.create(urlString), NOOP_URL_STREAM_HANDLER);
        return new AbstractResource() {
            @Override
            public String getDescription() {
                return "synthetic resource [" + urlString + "]";
            }

            @Override
            public URL getURL() {
                return url;
            }

            @Override
            public InputStream getInputStream() {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static ResourcePatternResolver stubResolver(Resource... resources) {
        return new ResourcePatternResolver() {
            @Override
            public Resource[] getResources(String locationPattern) throws IOException {
                return resources;
            }

            @Override
            public Resource getResource(String location) {
                throw new UnsupportedOperationException();
            }

            @Override
            public ClassLoader getClassLoader() {
                return getClass().getClassLoader();
            }
        };
    }
}
