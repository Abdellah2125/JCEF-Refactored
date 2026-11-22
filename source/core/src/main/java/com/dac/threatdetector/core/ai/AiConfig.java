package com.dac.threatdetector.core.ai;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Provider settings persisted in the app config directory. Keys are write-only. */
public final class AiConfig {
    private AiConfig() {}

    static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .setSerializationInclusion(JsonInclude.Include.ALWAYS);

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ProviderConfig(String apiKey, String model, String baseUrl) {
        public ProviderConfig() {
            this(null, null, null);
        }

        public boolean hasKey() {
            return apiKey != null && !apiKey.trim().isEmpty();
        }

        public String keyHint() {
            String key = apiKey == null ? "" : apiKey.trim();
            if (key.isEmpty()) return "";
            int len = key.codePointCount(0, key.length());
            int take = Math.min(4, len);
            int start = key.offsetByCodePoints(key.length(), -take);
            return key.substring(start);
        }

        public ProviderConfig withApiKey(String value) {
            return new ProviderConfig(value, model, baseUrl);
        }

        public ProviderConfig withModel(String value) {
            return new ProviderConfig(apiKey, value, baseUrl);
        }

        public ProviderConfig withBaseUrl(String value) {
            return new ProviderConfig(apiKey, model, value);
        }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record ProvidersConfig(ProviderConfig groq, ProviderConfig gemini, ProviderConfig custom) {
        public ProvidersConfig() {
            this(new ProviderConfig(), new ProviderConfig(), new ProviderConfig());
        }

        public ProviderConfig get(String id) {
            if (AiTypes.PROVIDER_GROQ.equals(id)) return groq == null ? new ProviderConfig() : groq;
            if (AiTypes.PROVIDER_GEMINI.equals(id)) return gemini == null ? new ProviderConfig() : gemini;
            if (AiTypes.PROVIDER_CUSTOM.equals(id)) return custom == null ? new ProviderConfig() : custom;
            return null;
        }

        public ProvidersConfig with(String id, ProviderConfig cfg) {
            ProviderConfig next = cfg == null ? new ProviderConfig() : cfg;
            if (AiTypes.PROVIDER_GROQ.equals(id)) return new ProvidersConfig(next, geminiOrDefault(), customOrDefault());
            if (AiTypes.PROVIDER_GEMINI.equals(id)) return new ProvidersConfig(groqOrDefault(), next, customOrDefault());
            if (AiTypes.PROVIDER_CUSTOM.equals(id)) return new ProvidersConfig(groqOrDefault(), geminiOrDefault(), next);
            return this;
        }

        private ProviderConfig groqOrDefault() { return groq == null ? new ProviderConfig() : groq; }
        private ProviderConfig geminiOrDefault() { return gemini == null ? new ProviderConfig() : gemini; }
        private ProviderConfig customOrDefault() { return custom == null ? new ProviderConfig() : custom; }
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Config(boolean consent, ProvidersConfig providers) {
        public Config() {
            this(false, new ProvidersConfig());
        }

        public static Config defaults() {
            return new Config(false, new ProvidersConfig());
        }

        public static Config load(Path path) {
            if (path == null) return defaults();
            try {
                String text = Files.readString(path);
                if (text == null || text.isBlank()) return defaults();
                JsonNode root = JSON.readTree(text);
                if (root == null || !root.isObject()) return defaults();
                boolean consent = root.path("consent").isBoolean() && root.path("consent").asBoolean(false);
                JsonNode ps = root.path("providers");
                ProvidersConfig providers = new ProvidersConfig(
                        readProvider(ps.path(AiTypes.PROVIDER_GROQ)),
                        readProvider(ps.path(AiTypes.PROVIDER_GEMINI)),
                        readProvider(ps.path(AiTypes.PROVIDER_CUSTOM)));
                return new Config(consent, providers);
            } catch (Exception ignored) {
                return defaults();
            }
        }

        private static ProviderConfig readProvider(JsonNode node) {
            if (node == null || !node.isObject()) return new ProviderConfig();
            return new ProviderConfig(
                    nullableString(node.get("apiKey")),
                    nullableString(node.get("model")),
                    nullableString(node.get("baseUrl")));
        }

        private static String nullableString(JsonNode node) {
            if (node == null || node.isNull()) return null;
            if (!node.isTextual()) return null;
            return node.asText();
        }

        public void save(Path path) throws IOException {
            if (path == null) throw new IOException("Missing config path");
            Path parent = path.getParent();
            if (parent != null) Files.createDirectories(parent);
            byte[] bytes = toPrettyBytes();
            Files.write(path, bytes);
        }

        byte[] toPrettyBytes() throws IOException {
            try {
                return JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(normalized());
            } catch (JsonProcessingException e) {
                throw new IOException("Invalid AI config", e);
            }
        }

        private Config normalized() {
            ProvidersConfig p = providers == null ? new ProvidersConfig() : providers;
            return new Config(consent, new ProvidersConfig(
                    p.groqOrDefault(), p.geminiOrDefault(), p.customOrDefault()));
        }
    }
}
