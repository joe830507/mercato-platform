package io.github.joe830507.mercato.arch;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.lang.ArchRule;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Reusable ArchUnit rules enforcing mercato modular monolith boundaries.
 * Domain modules are discovered dynamically so any future module is automatically guarded.
 */
public final class ModuleBoundaryRules {

    public static final String BASE_PACKAGE = "io.github.joe830507.mercato";

    public static final List<String> BASELINE_DOMAIN_MODULES = List.of(
            "iam",
            "catalog",
            "search",
            "cart",
            "inventory",
            "ordering",
            "payment"
    );

    private static final Set<String> NON_DOMAIN_TOP_PACKAGES = Set.of("libs", "app", "arch");

    private ModuleBoundaryRules() {
    }

    /**
     * Dynamically discovers all top-level domain module packages directly under {@code rootPackage},
     * excluding shared technical/app/test top-level packages ({@code libs}, {@code app}, {@code arch}).
     */
    public static Set<String> discoverDomainModules(JavaClasses classes, String rootPackage) {
        String prefix = rootPackage + ".";
        return classes.stream()
                .map(JavaClass::getPackageName)
                .filter(pkg -> pkg.startsWith(prefix))
                .map(pkg -> {
                    String remainder = pkg.substring(prefix.length());
                    int dot = remainder.indexOf('.');
                    return dot >= 0 ? remainder.substring(0, dot) : remainder;
                })
                .filter(name -> !name.isEmpty() && !NON_DOMAIN_TOP_PACKAGES.contains(name))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /**
     * Enforces an API-only whitelist: classes outside {@code <rootPackage>.<targetModule>..} may
     * only depend on classes inside {@code <rootPackage>.<targetModule>.api..}. Access to the
     * module's root package, {@code internal..}, or any non-{@code api} subpackage is forbidden.
     *
     * Note: Spring Modulith only exposes subpackages under {@code api} if those subpackages are
     * explicitly annotated with {@code @NamedInterface("api")} in their own {@code package-info.java}.
     */
    public static ArchRule onlyApiPackageMayBeAccessedFromOutsideModule(String rootPackage, String targetModule) {
        DescribedPredicate<JavaClass> nonApiInTargetModule = JavaClass.Predicates
                .resideInAPackage(rootPackage + "." + targetModule + "..")
                .and(DescribedPredicate.not(
                        JavaClass.Predicates.resideInAPackage(rootPackage + "." + targetModule + ".api..")
                ))
                .as("non-api classes in module '%s'", targetModule);

        return noClasses()
                .that().resideOutsideOfPackage(rootPackage + "." + targetModule + "..")
                .should().dependOnClassesThat(nonApiInTargetModule)
                .because("Module '" + targetModule + "' may only be accessed via '"
                        + rootPackage + "." + targetModule + ".api..' from outside the module");
    }

    /**
     * Generated jOOQ classes ({@code <module>.internal.jooq..}) may only be used by the
     * {@code internal..} packages of the same module.
     */
    public static ArchRule generatedJooqClassesAreOnlyUsedByOwnInternalPackages(String rootPackage, String module) {
        String internalPackage = rootPackage + "." + module + ".internal";
        return noClasses()
                .that().resideOutsideOfPackage(internalPackage + "..")
                .should().dependOnClassesThat().resideInAPackage(internalPackage + ".jooq..")
                .because("Generated jOOQ classes expose the tables of module '" + module + "'");
    }

    /**
     * Generated jOOQ classes anywhere else would escape
     * {@link #generatedJooqClassesAreOnlyUsedByOwnInternalPackages}.
     */
    public static ArchRule generatedJooqClassesResideInInternalJooqPackages(String rootPackage) {
        return classes()
                .that().areAssignableTo("org.jooq.Table")
                .or().areAssignableTo("org.jooq.Record")
                .or().areAssignableTo("org.jooq.Schema")
                .or().areAssignableTo("org.jooq.Catalog")
                .should().resideInAPackage(rootPackage + ".*.internal.jooq..")
                .because("Generated jOOQ classes must stay in the internal.jooq package of their module");
    }

    /**
     * Prevents cyclic dependencies across all dynamically discovered domain modules.
     */
    public static ArchRule noCyclesBetweenDomainModules(String rootPackage, Collection<String> domainModules) {
        String modulePattern = String.join("|", domainModules);
        return slices()
                .matching(rootPackage + ".(" + modulePattern + ")..")
                .should().beFreeOfCycles()
                .because("Domain modules must not have cyclic dependencies");
    }

    /**
     * Enforces an allowlist for shared technical libs: classes under {@code <rootPackage>.libs..}
     * may only depend on other {@code libs..} classes or external (non-{@code rootPackage}) classes.
     * Automatically blocks dependencies on any current or future domain module and on {@code app}.
     */
    public static ArchRule libsMustOnlyDependOnLibsAndExternalClasses(String rootPackage) {
        DescribedPredicate<JavaClass> nonLibsProjectClass = JavaClass.Predicates
                .resideInAPackage(rootPackage + "..")
                .and(DescribedPredicate.not(
                        JavaClass.Predicates.resideInAPackage(rootPackage + ".libs..")
                ))
                .as("non-libs classes under '%s'", rootPackage);

        return noClasses()
                .that().resideInAPackage(rootPackage + ".libs..")
                .should().dependOnClassesThat(nonLibsProjectClass)
                .because("Shared technical libs must remain domain-agnostic and never depend on domain modules or app");
    }

    /**
     * Prevents domain module api packages from leaking or depending on internal packages.
     */
    public static ArchRule domainApiMustNotDependOnInternal(String rootPackage) {
        return noClasses()
                .that().resideInAPackage(rootPackage + "..api..")
                .should().dependOnClassesThat().resideInAPackage(rootPackage + "..internal..")
                .because("Module public API packages must not depend on internal implementation packages");
    }

    /**
     * Enforces Mock PSP isolation (docs/design/payment.md §10.4): no package inside {@code payment}
     * outside {@code payment.internal.mockpsp..} may depend on Mock PSP classes.
     */
    public static ArchRule paymentMustNotDependOnMockPsp(String rootPackage) {
        String mockPspPackage = rootPackage + ".payment.internal.mockpsp..";
        return noClasses()
                .that().resideInAPackage(rootPackage + ".payment..")
                .and().resideOutsideOfPackage(mockPspPackage)
                .should().dependOnClassesThat().resideInAPackage(mockPspPackage)
                .because("Mock PSP must only be accessed through PaymentGateway and WebhookAdapter");
    }
}
