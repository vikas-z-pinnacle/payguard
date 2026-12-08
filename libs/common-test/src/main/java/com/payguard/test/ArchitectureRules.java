package com.payguard.test;

/**
 * Package conventions of the hexagonal layout (ADR-0014), shared by every service's
 * ArchitectureTest: {@code <base>.domain}, {@code <base>.application}, {@code <base>.adapter..}.
 */
public final class ArchitectureRules {

    private ArchitectureRules() {}

    public static String domain(String base) { return base + ".domain.."; }
    public static String application(String base) { return base + ".application.."; }
    public static String adapters(String base) { return base + ".adapter.."; }
}
