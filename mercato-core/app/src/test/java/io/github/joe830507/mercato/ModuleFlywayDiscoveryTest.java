package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;
import org.springframework.core.io.support.ResourcePatternResolver;

class ModuleFlywayDiscoveryTest {

    @Test
    void discoversEighthModuleAndRepeatableMigrationsInDeterministicOrder() throws Exception {
        ResourcePatternResolver syntheticResolver = stubResolver(
                new UrlResource(URI.create("file:///virtual/db/migration/promotion/V1__init_schema.sql")),
                new UrlResource(URI.create("file:///virtual/db/migration/promotion/R__refresh_views.sql")),
                new UrlResource(URI.create("file:///virtual/db/migration/cart/V1__init_schema.sql")),
                new UrlResource(URI.create("file:///virtual/db/migration/cart/V2.1__add_items.sql"))
        );

        List<String> modules = ModuleFlywayConfiguration.discoverMigrationModules(syntheticResolver);

        assertThat(modules).containsExactly("cart", "promotion");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "v1__init_schema.sql",
            "V2_single_underscore.sql",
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
