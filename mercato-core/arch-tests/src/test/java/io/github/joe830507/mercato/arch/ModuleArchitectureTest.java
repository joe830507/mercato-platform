package io.github.joe830507.mercato.arch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.github.joe830507.mercato.MercatoApplication;
import io.github.joe830507.mercato.ModuleFlywayConfiguration;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.modulith.core.ApplicationModules;

class ModuleArchitectureTest {

    private static final JavaClasses PRODUCTION_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(ModuleBoundaryRules.BASE_PACKAGE);

    private static final Set<String> DISCOVERED_DOMAIN_MODULES =
            ModuleBoundaryRules.discoverDomainModules(PRODUCTION_CLASSES, ModuleBoundaryRules.BASE_PACKAGE);

    @Test
    void dynamicallyDiscoveredDomainModulesIncludeAllSevenBaselineModules() {
        assertThat(DISCOVERED_DOMAIN_MODULES)
                .as("Dynamic ArchUnit module discovery must include all 7 baseline domain modules")
                .containsAll(ModuleBoundaryRules.BASELINE_DOMAIN_MODULES);
    }

    @Test
    void crossModuleAccessIsRestrictedToApiPackageOnly() {
        for (String targetModule : DISCOVERED_DOMAIN_MODULES) {
            ModuleBoundaryRules.onlyApiPackageMayBeAccessedFromOutsideModule(
                            ModuleBoundaryRules.BASE_PACKAGE, targetModule)
                    .check(PRODUCTION_CLASSES);
        }
    }

    @Test
    void generatedJooqClassesAreOnlyUsedByInternalPackagesOfTheirOwnModule() {
        for (String module : DISCOVERED_DOMAIN_MODULES) {
            ModuleBoundaryRules.generatedJooqClassesAreOnlyUsedByOwnInternalPackages(
                            ModuleBoundaryRules.BASE_PACKAGE, module)
                    .check(PRODUCTION_CLASSES);
        }
    }

    @Test
    void generatedJooqClassesResideInInternalJooqPackages() {
        ModuleBoundaryRules.generatedJooqClassesResideInInternalJooqPackages(ModuleBoundaryRules.BASE_PACKAGE)
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void noCyclesBetweenDomainModules() {
        ModuleBoundaryRules.noCyclesBetweenDomainModules(
                        ModuleBoundaryRules.BASE_PACKAGE, DISCOVERED_DOMAIN_MODULES)
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void libsOnlyDependOnLibsAndExternalClasses() {
        ModuleBoundaryRules.libsMustOnlyDependOnLibsAndExternalClasses(ModuleBoundaryRules.BASE_PACKAGE)
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void domainApiPackagesDoNotDependOnInternalPackages() {
        ModuleBoundaryRules.domainApiMustNotDependOnInternal(ModuleBoundaryRules.BASE_PACKAGE)
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void paymentPackagesOutsideMockPspDoNotDependOnMockPsp() {
        ModuleBoundaryRules.paymentMustNotDependOnMockPsp(ModuleBoundaryRules.BASE_PACKAGE)
                .check(PRODUCTION_CLASSES);
    }

    @Test
    void springModulithDiscoversAllDomainModulesAndVerifiesCleanly() {
        ApplicationModules modules = ApplicationModules.of(MercatoApplication.class);

        List<String> discoveredModuleNames = modules.stream()
                .map(module -> module.getIdentifier().toString())
                .toList();

        assertThat(discoveredModuleNames)
                .as("Spring Modulith must discover all dynamically discovered domain modules")
                .containsAll(ModuleBoundaryRules.BASELINE_DOMAIN_MODULES)
                .containsAll(DISCOVERED_DOMAIN_MODULES);

        modules.verify();
    }

    @Test
    void everyDiscoveredDomainModuleHasFlywayMigrationResources() throws IOException {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        for (String module : DISCOVERED_DOMAIN_MODULES) {
            assertThat(ModuleFlywayConfiguration.hasValidMigrationForModule(resolver, module))
                    .as("Domain module '%s' must provide at least one valid Flyway migration (V*__*.sql or R__*.sql) under db/migration/%s/",
                            module, module)
                    .isTrue();
        }
    }

    @Test
    void apiOnlyRuleFailsOnCrossModuleInternalAccessFixture() {
        String fixtureRoot = "io.github.joe830507.mercato.arch.fixtures";
        JavaClasses fixtureClasses = new ClassFileImporter().importPackages(fixtureRoot);

        assertThatThrownBy(() ->
                ModuleBoundaryRules.onlyApiPackageMayBeAccessedFromOutsideModule(fixtureRoot, "alpha")
                        .check(fixtureClasses)
        )
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("ForbiddenTarget")
                .hasMessageContaining("ViolatingCaller");
    }

    @Test
    void apiOnlyRuleFailsOnCrossModuleRootPackageAccessFixture() {
        String fixtureRoot = "io.github.joe830507.mercato.arch.fixtures";
        JavaClasses fixtureClasses = new ClassFileImporter().importPackages(fixtureRoot);

        assertThatThrownBy(() ->
                ModuleBoundaryRules.onlyApiPackageMayBeAccessedFromOutsideModule(fixtureRoot, "inventory")
                        .check(fixtureClasses)
        )
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("StockRepository")
                .hasMessageContaining("RootLeakCaller");
    }

    @Test
    void jooqUsageRuleFailsOnCrossModuleAccessFixture() {
        String fixtureRoot = "io.github.joe830507.mercato.arch.fixtures";
        JavaClasses fixtureClasses = new ClassFileImporter().importPackages(fixtureRoot);

        assertThatThrownBy(() ->
                ModuleBoundaryRules.generatedJooqClassesAreOnlyUsedByOwnInternalPackages(fixtureRoot, "alpha")
                        .check(fixtureClasses)
        )
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("AlphaTable")
                .hasMessageContaining("JooqLeakCaller");
    }

    @Test
    void jooqLocationRuleFailsOnMisplacedTableFixture() {
        String fixtureRoot = "io.github.joe830507.mercato.arch.fixtures";
        JavaClasses fixtureClasses = new ClassFileImporter().importPackages(fixtureRoot);

        assertThatThrownBy(() ->
                ModuleBoundaryRules.generatedJooqClassesResideInInternalJooqPackages(fixtureRoot)
                        .check(fixtureClasses)
        )
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("MisplacedTable")
                .hasMessageNotContaining("AlphaTable");
    }

    @Test
    void libsAllowlistRuleFailsOnHypotheticalEighthModuleFixture() {
        String fixtureRoot = "io.github.joe830507.mercato.arch.fixtures";
        JavaClasses fixtureClasses = new ClassFileImporter().importPackages(fixtureRoot);

        assertThatThrownBy(() ->
                ModuleBoundaryRules.libsMustOnlyDependOnLibsAndExternalClasses(fixtureRoot)
                        .check(fixtureClasses)
        )
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("PromotionApi")
                .hasMessageContaining("BadLibHelper");
    }
}
