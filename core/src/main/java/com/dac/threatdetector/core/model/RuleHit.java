package com.dac.threatdetector.core.model;

import java.util.Objects;

/** One heuristic rule that fired. Mirrors the Rust RuleHit struct. */
public record RuleHit(String id, String description, int points) {
    public RuleHit {
        id = Objects.requireNonNullElse(id, "");
        description = Objects.requireNonNullElse(description, "");
    }
}
