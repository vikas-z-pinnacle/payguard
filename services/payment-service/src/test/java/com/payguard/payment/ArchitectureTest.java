package com.payguard.payment;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.payguard.test.ArchitectureRules;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/** Hexagonal dependency rule (ADR-0014): adapter -> application -> domain, never the reverse. */
@AnalyzeClasses(packages = "com.payguard.payment", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final String BASE = "com.payguard.payment";

    @ArchTest
    static final ArchRule domainIsPlainJava = noClasses().that().resideInAPackage(ArchitectureRules.domain(BASE))
            .should().dependOnClassesThat().resideInAnyPackage("org.springframework..", "jakarta..", "java.sql..",
                    "org.apache.kafka..", "com.payguard.events..", ArchitectureRules.application(BASE), ArchitectureRules.adapters(BASE));

    @ArchTest
    static final ArchRule applicationDoesNotKnowAdapters = noClasses().that().resideInAPackage(ArchitectureRules.application(BASE))
            .should().dependOnClassesThat().resideInAnyPackage(ArchitectureRules.adapters(BASE), "org.springframework.web..",
                    "org.springframework.jdbc..", "org.springframework.kafka..", "org.springframework.data..", "java.sql..",
                    "com.payguard.events..");
}
