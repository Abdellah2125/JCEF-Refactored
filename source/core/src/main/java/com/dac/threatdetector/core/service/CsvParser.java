package com.dac.threatdetector.core.service;

import com.dac.threatdetector.core.error.ThreatException;
import com.dac.threatdetector.core.model.InputType;
import com.dac.threatdetector.core.model.NotVerifiedReason;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

/**
 * Flexible CSV parser for batch analysis, translated from csv_parser.rs.
 * Recognizes typed (id,input_type,content) and plain (first column) dialects;
 * bad rows become NotVerified items, only file-level limits abort the file.
 */
public final class CsvParser {

    public static final long MAX_CSV_SIZE = 1024L * 1024L;
    public static final int MAX_CSV_ROWS = 5000;

    public record CsvRowItem(
            String id,
            InputType inputType,
            String content,
            int rowIndex,
            NotVerifiedReason parseError) {
    }

    private enum Dialect {
        TYPED,
        PLAIN
    }

    private CsvParser() {
    }

    public static List<CsvRowItem> parseCsvFile(Path path) throws ThreatException {
        if (path == null || !Files.exists(path)) {
            throw ThreatException.csvFile("File does not exist: " + path);
        }
        long size;
        try {
            size = Files.size(path);
        } catch (IOException | IllegalStateException e) {
            throw ThreatException.io(String.valueOf(e.getMessage()));
        }
        ensureUsableCsv("", size);
        String text;
        try {
            text = Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw ThreatException.io(String.valueOf(e.getMessage()));
        }
        return parseRows(path.toString(), text);
    }

    public static List<CsvRowItem> parseCsvText(String label, String text) throws ThreatException {
        ensureUsableCsv(label, text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length);
        return parseRows(label, text);
    }

    /** Shared empty/oversize gate; {@code label} is empty for file-based input. */
    private static void ensureUsableCsv(String label, long size) throws ThreatException {
        String named = label == null || label.isEmpty() ? "" : " '" + label + "'";
        if (size == 0) {
            throw ThreatException.csvFile("CSV file" + named + " is empty");
        }
        if (size > MAX_CSV_SIZE) {
            throw ThreatException.csvFile("CSV file" + named + " size (" + size
                    + " bytes) exceeds limit (" + MAX_CSV_SIZE + " bytes)");
        }
    }

    private static List<CsvRowItem> parseRows(String label, String rawText) throws ThreatException {
        // Rust strip_prefix removes exactly one leading BOM.
        String text = rawText.startsWith("\uFEFF") ? rawText.substring(1) : rawText;
        List<CsvRowItem> items = new ArrayList<>();
        Dialect dialect = null;
        int rowNum = 0;

        /*
         * Parse the complete document, not individual physical lines. A quoted
         * CSV field may legally contain commas, quotes, and newline characters.
         * Splitting on '\\n' before parsing breaks those records into fragments.
         */
        try (CSVParser parser = CSVParser.parse(text, CSVFormat.DEFAULT)) {
            for (CSVRecord record : parser) {
                rowNum++;
                List<String> fields = new ArrayList<>(record.size());
                boolean blank = true;
                for (String value : record) {
                    fields.add(value);
                    if (!value.isBlank()) {
                        blank = false;
                    }
                }
                if (blank) {
                    continue;
                }

                if (dialect == null) {
                    Dialect header = headerDialect(fields);
                    if (header != null) {
                        dialect = header;
                        continue;
                    }
                    dialect = sniffDialect(fields);
                }

                if (items.size() >= MAX_CSV_ROWS) {
                    throw ThreatException.csvFile("CSV file '" + label
                            + "' has more than the maximum of " + MAX_CSV_ROWS + " data rows");
                }

                CsvRowItem item = dialect == Dialect.TYPED
                        ? parseTypedRow(fields, rowNum)
                        : parsePlainRow(fields, rowNum);
                if (item != null) {
                    items.add(item);
                }
            }
        } catch (IOException e) {
            // Preserve already parsed rows and represent the malformed record
            // as NotVerified instead of silently dropping it or crashing the batch.
            items.add(malformedRow(Math.max(1, rowNum + 1)));
        }

        if (items.isEmpty()) {
            throw ThreatException.csvFile("CSV file '" + label + "' contains no readable rows");
        }
        return items;
    }

    /** Returns the dialect when {@code fields} is a header row, otherwise null. */
    private static Dialect headerDialect(List<String> fields) {
        String f0 = unquote(field(fields, 0)).strip().toLowerCase(Locale.ROOT);
        String f1 = unquote(field(fields, 1)).strip().toLowerCase(Locale.ROOT);
        if ("input".equals(f0)) {
            return Dialect.PLAIN;
        }
        if ("input_type".equals(f1) || "type".equals(f1)) {
            return Dialect.TYPED;
        }
        return null;
    }

    private static Dialect sniffDialect(List<String> fields) {
        String f1 = field(fields, 1).strip().toUpperCase(Locale.ROOT);
        return "URL".equals(f1) || "MESSAGE".equals(f1) ? Dialect.TYPED : Dialect.PLAIN;
    }

    private static String unquote(String field) {
        String f = field.strip();
        return f.length() >= 2 && f.startsWith("\"") && f.endsWith("\"")
                ? f.substring(1, f.length() - 1) : f;
    }

    private static CsvRowItem malformedRow(int rowNum) {
        return new CsvRowItem("row-" + rowNum, InputType.MESSAGE, "", rowNum,
                new NotVerifiedReason.InvalidCsvRow(rowNum, "Malformed CSV record"));
    }

    private static CsvRowItem parseTypedRow(List<String> fields, int rowNum) {
        String id = field(fields, 0).strip();
        String rawType = field(fields, 1).strip().toUpperCase(Locale.ROOT);
        String content = field(fields, 2).strip();
        String rowId = id.isEmpty() ? "row-" + rowNum : id;
        InputType type = switch (rawType) {
            case "URL" -> InputType.URL;
            case "MESSAGE" -> InputType.MESSAGE;
            default -> null;
        };
        if (type == null) {
            return new CsvRowItem(rowId, InputType.MESSAGE, content, rowNum,
                    new NotVerifiedReason.InvalidCsvRow(rowNum,
                            "Unknown input type '" + rawType + "'"));
        }
        return new CsvRowItem(rowId, type, content, rowNum, null);
    }

    private static CsvRowItem parsePlainRow(List<String> fields, int rowNum) {
        String content = field(fields, 0).strip();
        if (content.isEmpty()) {
            return null;
        }
        return new CsvRowItem("row-" + rowNum, Validator.detectInputType(content),
                content, rowNum, null);
    }

    private static String field(List<String> fields, int index) {
        return index < fields.size() ? fields.get(index) : "";
    }
}
