package com.ai.code.review.architecture;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static java.util.Map.entry;

/**
 * Enforces the one-way module dependency table of spec §3.3.
 *
 * <p>Modules are packages below {@code com.ai.code.review}, so sub-packages belong to their parent
 * module ({@code scm.gitlab} to {@code scm}, {@code bootstrap.config} to {@code bootstrap}). The
 * root package is part of {@code bootstrap}: it only holds the Spring Boot entry point.
 */
@AnalyzeClasses(packages = "com.ai.code.review")
class ArchitectureTest {

    private static final String ROOT_PACKAGE = "com.ai.code.review";

    /** Module to the modules it may depend on (spec §3.3). */
    private static final Map<String, Set<String>> ALLOWED_DEPENDENCIES = Map.ofEntries(
        entry("contract", Set.of()),
        entry("trigger", Set.of("contract")),
        entry("scm", Set.of("contract")),
        entry("context", Set.of("contract")),
        entry("tool", Set.of("contract")),
        entry("agent", Set.of("contract")),
        entry("orchestration", Set.of("contract", "agent")),
        entry("aggregation", Set.of("contract")),
        entry("report", Set.of("contract")),
        entry("memory", Set.of("contract")),
        entry("application", Set.of("contract", "context", "tool", "orchestration",
            "aggregation", "report", "memory")),
        entry("bootstrap", Set.of("contract", "trigger", "scm", "context", "tool", "agent",
            "orchestration", "aggregation", "report", "memory", "application")));

    private static final Set<String> MODULES = ALLOWED_DEPENDENCIES.keySet();

    @ArchTest
    static void modulesFollowAllowedDependencyTable(JavaClasses classes) {
        for (String module : MODULES) {
            onlyDependsOn(module, ALLOWED_DEPENDENCIES.get(module)).check(classes);
        }
    }

    @ArchTest
    static void moduleGraphHasNoCycles(JavaClasses classes) {
        SlicesRuleDefinition.slices()
            .matching(ROOT_PACKAGE + ".(*)..")
            .should().beFreeOfCycles()
            .check(classes);
    }

    @ArchTest
    static void contractHasNoProjectDependencies(JavaClasses classes) {
        onlyDependsOn("contract", Set.of()).check(classes);
    }

    @ArchTest
    static void coreModulesDoNotDependOnBootstrap(JavaClasses classes) {
        Set<String> coreModules = new LinkedHashSet<>(MODULES);
        coreModules.remove("bootstrap");
        noClasses().that().resideInAnyPackage(packagePatterns(coreModules))
            .should().dependOnClassesThat().resideInAnyPackage(packagePatterns("bootstrap"))
            .because("bootstrap is the composition root, so nothing may depend on it")
            .check(classes);
    }

    @ArchTest
    static void coreModulesDoNotImportScmSdks(JavaClasses classes) {
        noClasses().that().resideOutsideOfPackage("..scm..")
            .should().dependOnClassesThat().resideInAnyPackage("org.gitlab4j..", "org.kohsuke..", "org.gitlab..")
            .because("SCM SDK types stay inside scm; every other module uses the contract ports")
            .check(classes);
    }

    @ArchTest
    static void reportHasNoImplementationDependencies(JavaClasses classes) {
        noClasses().that().resideInAnyPackage(packagePatterns("report"))
            .should().dependOnClassesThat()
            .resideInAnyPackage(packagePatterns(Set.of("agent", "aggregation", "orchestration", "scm")))
            .because("report only knows contract and must not reach into implementation modules")
            .check(classes);
    }

    @ArchTest
    static void triggerDependsOnlyOnContract(JavaClasses classes) {
        onlyDependsOn("trigger", Set.of("contract")).check(classes);
    }

    /**
     * Classes of {@code module} may not depend on any project class outside {@code module} and the
     * {@code allowedModules}.
     */
    private static ArchRule onlyDependsOn(String module, Set<String> allowedModules) {
        Set<String> permitted = new LinkedHashSet<>(allowedModules);
        permitted.add(module);
        return noClasses().that().resideInAnyPackage(packagePatterns(module))
            .should().dependOnClassesThat(projectClassesOutside(permitted))
            .because(module + " may not depend on a project package outside " + permitted);
    }

    private static DescribedPredicate<JavaClass> projectClassesOutside(Set<String> permittedModules) {
        return resideInAnyPackage(ROOT_PACKAGE, ROOT_PACKAGE + "..")
            .and(not(resideInAnyPackage(packagePatterns(permittedModules))));
    }

    /** Package patterns of a module; the root package counts as part of {@code bootstrap}. */
    private static String[] packagePatterns(String module) {
        return "bootstrap".equals(module)
            ? new String[] {ROOT_PACKAGE, "..bootstrap.."}
            : new String[] {".." + module + ".."};
    }

    private static String[] packagePatterns(Collection<String> modules) {
        List<String> patterns = new ArrayList<>();
        for (String module : modules) {
            patterns.addAll(List.of(packagePatterns(module)));
        }
        return patterns.toArray(String[]::new);
    }
}
