package com.dac.threatdetector.core.model;

/**
 * Why an input could not be verified. Mirrors the Rust enum-with-data as a
 * sealed hierarchy; simple variants expose their type name as debugKind.
 */
public sealed interface NotVerifiedReason {

    String message();

    default String debugKind() {
        return getClass().getSimpleName();
    }

    record EmptyInput() implements NotVerifiedReason {
        public String message() { return "Input is empty"; }
    }

    record WhitespaceOnly() implements NotVerifiedReason {
        public String message() { return "Input contains only whitespace"; }
    }

    record MalformedUrl(String details) implements NotVerifiedReason {
        public String message() { return "Malformed URL format: " + details; }
        public String debugKind() { return "MalformedUrl(\"" + details + "\")"; }
    }

    record OversizedInput(long length, int max) implements NotVerifiedReason {
        public String message() {
            return "Input size (" + length + " chars) exceeds limit (" + max + " chars)";
        }

        public String debugKind() {
            return "OversizedInput { length: " + length + ", max: " + max + " }";
        }
    }

    record InvalidCsvRow(int row, String details) implements NotVerifiedReason {
        public String message() { return "CSV row " + row + " invalid: " + details; }
        public String debugKind() {
            return "InvalidCsvRow { row: " + row + ", details: \"" + details + "\" }";
        }
    }

    record IoError(String details) implements NotVerifiedReason {
        public String message() { return "I/O error: " + details; }
        public String debugKind() { return "IoError(\"" + details + "\")"; }
    }

    record BatchCancelled() implements NotVerifiedReason {
        public String message() { return "Batch processing was cancelled"; }
    }

    record ItemCancelled() implements NotVerifiedReason {
        public String message() { return "Analysis was cancelled for this item"; }
    }

    record ExecutionPanicked(String details) implements NotVerifiedReason {
        public String message() { return "Analysis task panicked: " + details; }
        public String debugKind() { return "ExecutionPanicked(\"" + details + "\")"; }
    }

    record Other(String details) implements NotVerifiedReason {
        public String message() { return details; }
        public String debugKind() { return "Other(\"" + details + "\")"; }
    }
}
