package com.payguard.notification;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.payguard.test.ArchitectureRules;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/** Hexagonal dependency rule (ADR-0014); outbound HTTP only through the SSRF-guarded sender and the secrets client. */
@AnalyzeClasses(packages = "com.payguard.notification", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final String BASE = "com.payguard.notification";

    @ArchTest
    static final ArchRule domainIsPlainJava = noClasses().that().resideInAPackage(ArchitectureRules.domain(BASE))
            .should().dependOnClassesThat().resideInAnyPackage("org.springframework..", "jakarta..", "org.apache.kafka..",
                    "org.apache.hc..", ArchitectureRules.application(BASE), ArchitectureRules.adapters(BASE));

    @ArchTest
    static final ArchRule applicationDoesNotKnowAdapters = noClasses().that().resideInAPackage(ArchitectureRules.application(BASE))
            .should().dependOnClassesThat().resideInAnyPackage(ArchitectureRules.adapters(BASE), "org.springframework.web..",
                    "org.springframework.jdbc..", "org.springframework.kafka..", "org.apache.hc..");

    @ArchTest
    static final ArchRule merchantUrlsAreOnlyCalledThroughTheGuardedSender = noClasses().that()
            .resideOutsideOfPackage(BASE + ".adapter.out.http..")
            .should().dependOnClassesThat().resideInAnyPackage("org.apache.hc..", "java.net.http..");
}
