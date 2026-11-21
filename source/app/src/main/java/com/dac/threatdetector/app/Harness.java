package com.dac.threatdetector.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;

/** Resources and reports used by the verification modes and the smoke scripts. */
final class Harness {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    static final String PERF_JS = script("perf");
    static final String COMPAT_JS = script("compat");
    static final String SMOKE_SET_THEME = script("smoke-set-theme");
    static final String SMOKE_CHECK_THEME = script("smoke-check-theme");
    static final String SMOKE_BATCH = script("smoke-batch");

    private Harness() {
    }

    private static String script(String name) {
        try (InputStream in = Harness.class.getResourceAsStream("/harness/" + name + ".js")) {
            if (in == null) {
                throw new IllegalStateException("Missing harness script " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    static String jsLiteral(String value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception error) {
            return "\"\"";
        }
    }

    static Path extractResource(String resource, String fileName) throws Exception {
        Path dir = Path.of(System.getenv("APPDATA"), "ThreatDetector", "testdata");
        Files.createDirectories(dir);
        Path target = dir.resolve(fileName);
        try (InputStream in = Harness.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("Missing resource " + resource);
            }
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return target;
    }

    static void writeReport(String fileName, Map<String, Object> report) throws IOException {
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(
                Path.of(System.getProperty("user.dir"), fileName).toFile(), report);
    }
}
