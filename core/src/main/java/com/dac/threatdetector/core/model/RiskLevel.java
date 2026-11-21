package com.dac.threatdetector.core.model;

import java.util.Locale;

/**
 * Risk level assessed from local heuristic rules.
 *
 * <p>Deliberately has no NOT_VERIFIED or UNKNOWN constant. A RiskLevel can only
 * exist when rules were evaluated. Java's enum is the direct equivalent of the
 * Rust enum and the compiler refuses any missing case in a switch expression.
 */
public enum RiskLevel {
    LOW,
    MEDIUM,
    HIGH;

    public String label() {
        String name = name();
        return name.charAt(0) + name.substring(1).toLowerCase(Locale.ROOT);
    }

    public String wireValue() {
        return name().toLowerCase(Locale.ROOT);
    }
}
