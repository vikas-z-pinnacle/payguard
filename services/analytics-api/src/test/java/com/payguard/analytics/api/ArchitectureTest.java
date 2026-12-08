package com.payguard.analytics.api;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.payguard.test.ArchitectureRules;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/** Hexagonal dependency rule (ADR-0014). Tenant scoping lives in the domain, SQL only in the ClickHouse adapter. */
@AnalyzeClasses(packages = "com.payguard.analytics.api", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final String BASE = "com.payguard.analytics.api";

    @ArchTest
    static final ArchRule domainIsPlainJava = noClasses().that().resideInAPackage(ArchitectureRules.domain(BASE))
            .should().dependOnClassesThat().resideInAnyPackage("org.springframework..", "jakarta..", "org.apache.kafka..",
                    "com.clickhouse..", ArchitectureRules.application(BASE), ArchitectureRules.adapters(BASE));

    @ArchTest
    static final ArchRule applicationDoesNotKnowAdapters = noClasses().that().resideInAPackage(ArchitectureRules.application(BASE))
            .should().dependOnClassesThat().resideInAnyPackage(ArchitectureRules.adapters(BASE), "org.springframework..",
                    "com.clickhouse..", "org.apache.kafka..");

    @ArchTest
    static final ArchRule onlyTheClickHouseAdapterTalksToClickHouse = noClasses().that()
            .resideOutsideOfPackages(BASE + ".adapter.out.clickhouse..", BASE)
            .should().dependOnClassesThat().resideInAPackage("com.clickhouse..");
}
