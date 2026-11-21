package com.dac.threatdetector.core.model;

import java.util.Locale;

/** Input classification, mirroring the Rust InputType enum. */
public enum InputType {
    URL,
    MESSAGE;

    public String wireValue() {
        return name().toLowerCase(Locale.ROOT);
    }

    /**
     * Exact wire values only. Rust's parse_input_type treats every other value
     * (including "URL" or " url ") as absent and falls back to auto-detection.
     */
    public static InputType fromWire(String raw) {
        if (raw == null) {
            return null;
        }
        for (InputType type : values()) {
            if (type.wireValue().equals(raw)) {
                return type;
            }
        }
        return null;
    }

    @Override
    public String toString() {
        return wireValue();
    }
}
