package com.dac.threatdetector.core.error;

import com.dac.threatdetector.core.model.NotVerifiedReason;

/**
 * Typed error used by the pure core. Every instance maps to an explicit
 * NotVerifiedReason; nothing here can yield "Low" or "safe".
 */
public final class ThreatException extends Exception {

    public enum Kind {
        EMPTY_INPUT, WHITESPACE_ONLY, OVERSIZED_INPUT, MALFORMED_URL,
        CSV_ROW_ERROR, CSV_FILE_ERROR, IO, CANCELLED, TASK_PANICKED, OTHER
    }

    private final Kind kind;
    private final long length;
    private final int max;
    private final int row;
    private final String details;

    private ThreatException(Kind kind, String message, long length, int max, int row, String details) {
        super(message);
        this.kind = kind;
        this.length = length;
        this.max = max;
        this.row = row;
        this.details = details;
    }

    private static ThreatException plain(Kind kind, String message) {
        return new ThreatException(kind, message, 0, 0, 0, "");
    }

    private static ThreatException withDetails(Kind kind, String message, String details) {
        return new ThreatException(kind, message, 0, 0, 0, details);
    }

    public static ThreatException emptyInput() {
        return plain(Kind.EMPTY_INPUT, "Input text is empty");
    }

    public static ThreatException whitespaceOnly() {
        return plain(Kind.WHITESPACE_ONLY, "Input text contains only whitespace");
    }

    public static ThreatException oversized(long length, int max) {
        return new ThreatException(Kind.OVERSIZED_INPUT,
                "Input exceeds maximum allowed length: length=" + length + ", max=" + max,
                length, max, 0, "");
    }

    public static ThreatException malformedUrl(String details) {
        return withDetails(Kind.MALFORMED_URL, "Malformed URL: " + details, details);
    }

    public static ThreatException csvRow(int row, String details) {
        return new ThreatException(Kind.CSV_ROW_ERROR,
                "CSV parsing error on row " + row + ": " + details, 0, 0, row, details);
    }

    public static ThreatException csvFile(String details) {
        return withDetails(Kind.CSV_FILE_ERROR, "CSV file error: " + details, details);
    }

    public static ThreatException io(String details) {
        return withDetails(Kind.IO, "I/O error: " + details, details);
    }

    public static ThreatException cancelled() {
        return plain(Kind.CANCELLED, "Operation cancelled by user or timeout");
    }

    public static ThreatException taskPanicked(String details) {
        return withDetails(Kind.TASK_PANICKED, "Task panicked during execution: " + details, details);
    }

    public static ThreatException other(String details) {
        return withDetails(Kind.OTHER, "General error: " + details, details);
    }

    /** Maps every failure to an explicit NotVerified reason. Never a risk level. */
    public NotVerifiedReason toNotVerifiedReason() {
        return switch (kind) {
            case EMPTY_INPUT -> new NotVerifiedReason.EmptyInput();
            case WHITESPACE_ONLY -> new NotVerifiedReason.WhitespaceOnly();
            case OVERSIZED_INPUT -> new NotVerifiedReason.OversizedInput(length, max);
            case MALFORMED_URL -> new NotVerifiedReason.MalformedUrl(details);
            case CSV_ROW_ERROR -> new NotVerifiedReason.InvalidCsvRow(row, details);
            case CSV_FILE_ERROR, IO -> new NotVerifiedReason.IoError(details);
            case CANCELLED -> new NotVerifiedReason.BatchCancelled();
            case TASK_PANICKED -> new NotVerifiedReason.ExecutionPanicked(details);
            case OTHER -> new NotVerifiedReason.Other(details);
        };
    }
}
