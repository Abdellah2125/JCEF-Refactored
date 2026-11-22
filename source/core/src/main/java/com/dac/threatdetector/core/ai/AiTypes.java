package com.dac.threatdetector.core.ai;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/** Shared DTOs and typed error for the AI overview feature. */
public final class AiTypes {
    private AiTypes() {}

    public static final String PROVIDER_GROQ = "groq";
    public static final String PROVIDER_GEMINI = "gemini";
    public static final String PROVIDER_CUSTOM = "custom";
    public static final List<String> PROVIDER_IDS = List.of(PROVIDER_GROQ, PROVIDER_GEMINI, PROVIDER_CUSTOM);

    public static String providerName(String id) {
        if (PROVIDER_GROQ.equals(id)) return "Groq";
        if (PROVIDER_GEMINI.equals(id)) return "Google Gemini";
        if (PROVIDER_CUSTOM.equals(id)) return "Custom OpenAI-compatible";
        return "AI provider";
    }

    public record ProviderStatus(
            String id,
            String name,
            boolean hasKey,
            String keyHint,
            String model,
            String baseUrl,
            String state,
            Long cooldownUntil) {}

    public record AiStatus(
            List<ProviderStatus> providers,
            boolean consentGiven,
            boolean available) {}

    public record OverviewRequest(String scope, JsonNode payload) {}

    public record Finding(String level, String text) {}

    public record Overview(
            String headline,
            String summary,
            List<Finding> findings,
            String explanation,
            List<String> tips,
            String provider,
            String model) {}

    public record SettingsPatch(
            String provider,
            String apiKey,
            String baseUrl,
            String model,
            Boolean consent) {}

    public record TestResult(boolean ok, String message, String model) {}

    public record ModelList(List<String> models) {}

    /** Wire-format AI error. Serialized as {code, message, retryAfterSeconds?}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AiErrorBody(String code, String message, Long retryAfterSeconds) {}

    /** Typed AI business error; never log keys or scanned content. */
    public static final class AiErrorException extends RuntimeException {
        private final String code;
        private final Long retryAfterSeconds;

        private AiErrorException(String code, String message, Long retryAfterSeconds) {
            super(message == null ? "AI overview is unavailable." : message);
            this.code = code == null ? "AllProvidersFailed" : code;
            this.retryAfterSeconds = retryAfterSeconds;
        }

        public String code() {
            return code;
        }

        public Long retryAfterSeconds() {
            return retryAfterSeconds;
        }

        public AiErrorBody body() {
            return new AiErrorBody(code, getMessage(), retryAfterSeconds);
        }

        public AiErrorException withRetry(long seconds) {
            return new AiErrorException(code, getMessage(), seconds);
        }

        @Override
        public String toString() {
            return code + ": " + getMessage();
        }

        public static AiErrorException of(String code, String message) {
            return new AiErrorException(code, message, null);
        }

        public static AiErrorException consent() {
            return of("NoConsent", "AI overview needs your consent in Settings.");
        }

        public static AiErrorException noKey() {
            return of("NoKey", "Add a provider key in Settings to use the AI overview.");
        }

        public static AiErrorException allFailed(Long seconds) {
            return new AiErrorException(
                    "AllProvidersFailed",
                    "All AI providers are unavailable right now.",
                    seconds);
        }
    }
}
