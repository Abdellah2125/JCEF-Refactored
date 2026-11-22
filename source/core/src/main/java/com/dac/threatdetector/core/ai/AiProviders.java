package com.dac.threatdetector.core.ai;

import com.dac.threatdetector.core.ai.AiConfig.ProviderConfig;
import com.dac.threatdetector.core.ai.AiTransport.HttpResponse;
import com.dac.threatdetector.core.ai.AiTransport.HttpTransport;
import com.dac.threatdetector.core.ai.AiTransport.Method;
import com.dac.threatdetector.core.ai.AiTransport.TransportException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** Provider adapters: Groq/OpenAI-compatible chat completions and Gemini generateContent. */
public final class AiProviders {
    private AiProviders() {}

    public static final String GROQ_BASE = "https://api.groq.com/openai/v1";
    public static final String GEMINI_BASE = "https://generativelanguage.googleapis.com/v1beta";

    public sealed interface AttemptError permits
            AttemptError.Unauthorized,
            AttemptError.RateLimited,
            AttemptError.Overloaded,
            AttemptError.Server,
            AttemptError.Timeout,
            AttemptError.Network,
            AttemptError.BadResponse,
            AttemptError.ModelNotFound {
        record Unauthorized() implements AttemptError {}
        record RateLimited(Long retryAfterSeconds) implements AttemptError {}
        record Overloaded() implements AttemptError {}
        record Server() implements AttemptError {}
        record Timeout() implements AttemptError {}
        record Network() implements AttemptError {}
        record BadResponse() implements AttemptError {}
        record ModelNotFound() implements AttemptError {}
    }

    public static final class AttemptException extends Exception {
        private final AttemptError error;

        public AttemptException(AttemptError error) {
            super(error == null ? "BadResponse" : error.toString());
            this.error = error == null ? new AttemptError.BadResponse() : error;
        }

        public AttemptError error() {
            return error;
        }
    }

    public static String defaultModel(String id) {
        if (AiTypes.PROVIDER_GROQ.equals(id)) return "openai/gpt-oss-120b";
        if (AiTypes.PROVIDER_GEMINI.equals(id)) return "gemini-3.1-flash-lite";
        return "";
    }

    public static List<String> preferredModels(String id) {
        if (AiTypes.PROVIDER_GROQ.equals(id)) {
            return List.of(
                    "openai/gpt-oss-120b",
                    "openai/gpt-oss-20b",
                    "qwen/qwen3.8-27b",
                    "allam-2-7b",
                    "llama-3.3-70b-versatile",
                    "llama-3.1-8b-instant");
        }
        if (AiTypes.PROVIDER_GEMINI.equals(id)) {
            return List.of(
                    "gemini-3.1-flash-lite",
                    "gemini-2.5-flash-lite",
                    "gemini-2.0-flash-lite",
                    "gemini-flash-lite-latest");
        }
        return List.of();
    }

    public static boolean chatCapable(String id, String model) {
        if (AiTypes.PROVIDER_GEMINI.equals(id)) return true;
        String lower = model == null ? "" : model.toLowerCase(Locale.ROOT);
        return !(lower.contains("whisper")
                || lower.contains("orpheus")
                || lower.contains("tts")
                || lower.contains("prompt-guard")
                || lower.contains("embed")
                || lower.contains("moderation"));
    }

    public static String baseUrl(String id, ProviderConfig cfg) {
        if (AiTypes.PROVIDER_GROQ.equals(id)) return GROQ_BASE;
        if (AiTypes.PROVIDER_GEMINI.equals(id)) return GEMINI_BASE;
        String raw = cfg == null || cfg.baseUrl() == null ? "" : cfg.baseUrl();
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        return trimmed;
    }

    static String apiKey(ProviderConfig cfg) {
        return cfg == null || cfg.apiKey() == null ? "" : cfg.apiKey().trim();
    }

    static AttemptError statusError(int status, Long retryAfter) {
        if (status >= 200 && status <= 299) return null;
        if (status == 401 || status == 403) return new AttemptError.Unauthorized();
        if (status == 429) return new AttemptError.RateLimited(retryAfter);
        if (status == 503 || status == 529) return new AttemptError.Overloaded();
        if (status >= 500 && status <= 599) return new AttemptError.Server();
        if (status == 404) return new AttemptError.ModelNotFound();
        return new AttemptError.BadResponse();
    }

    private static AttemptError mapTransport(TransportException err) {
        if (err != null && err.kind() == AiTransport.TransportErrorKind.TIMEOUT) {
            return new AttemptError.Timeout();
        }
        return new AttemptError.Network();
    }

    public static Optional<String> pickModel(String id, List<String> models) {
        List<String> safe = models == null ? List.of() : models;
        for (String wanted : preferredModels(id)) {
            for (String m : safe) {
                if (wanted.equals(m)) return Optional.of(wanted);
            }
        }
        for (String m : safe) {
            if (AiTypes.PROVIDER_GEMINI.equals(id)) {
                if (m != null && m.contains("flash-lite")) return Optional.of(m);
            } else if (AiTypes.PROVIDER_GROQ.equals(id)) {
                if (chatCapable(id, m)
                        && (m.contains("llama") || m.contains("gpt-oss") || m.contains("qwen") || m.contains("allam"))) {
                    return Optional.of(m);
                }
            } else if (chatCapable(id, m)) {
                return Optional.of(m);
            }
        }
        return Optional.empty();
    }

    public static List<String> parseOpenAiModels(JsonNode body) {
        List<String> out = new ArrayList<>();
        JsonNode data = body == null ? null : body.get("data");
        if (data == null || !data.isArray()) return out;
        for (JsonNode item : data) {
            JsonNode id = item == null ? null : item.get("id");
            if (id != null && id.isTextual()) out.add(id.asText());
        }
        return out;
    }

    public static List<String> parseGeminiModels(JsonNode body) {
        List<String> out = new ArrayList<>();
        JsonNode items = body == null ? null : body.get("models");
        if (items == null || !items.isArray()) return out;
        for (JsonNode item : items) {
            JsonNode methods = item == null ? null : item.get("supportedGenerationMethods");
            boolean generate = false;
            if (methods != null && methods.isArray()) {
                for (JsonNode m : methods) {
                    if (m != null && m.isTextual() && "generateContent".equals(m.asText())) {
                        generate = true;
                        break;
                    }
                }
            }
            if (!generate) continue;
            JsonNode name = item.get("name");
            if (name == null || !name.isTextual()) continue;
            String n = name.asText();
            while (n.startsWith("models/")) n = n.substring("models/".length());
            out.add(n);
        }
        return out;
    }

    public static Optional<String> parseOpenAiText(JsonNode body) {
        if (body == null) return Optional.empty();
        JsonNode choices = body.get("choices");
        if (choices == null || !choices.isArray() || choices.isEmpty()) return Optional.empty();
        JsonNode choice = choices.get(0);
        JsonNode message = choice == null ? null : choice.get("message");
        JsonNode content = message == null ? null : message.get("content");
        if (content != null && content.isTextual()) return Optional.of(content.asText());
        return Optional.empty();
    }

    public static Optional<String> parseGeminiText(JsonNode body) {
        if (body == null) return Optional.empty();
        JsonNode candidates = body.get("candidates");
        if (candidates == null || !candidates.isArray() || candidates.isEmpty()) return Optional.empty();
        JsonNode candidate = candidates.get(0);
        JsonNode content = candidate == null ? null : candidate.get("content");
        JsonNode parts = content == null ? null : content.get("parts");
        if (parts == null || !parts.isArray()) return Optional.empty();
        StringBuilder text = new StringBuilder();
        for (JsonNode part : parts) {
            JsonNode t = part == null ? null : part.get("text");
            if (t != null && t.isTextual()) text.append(t.asText());
        }
        if (text.length() == 0) return Optional.empty();
        return Optional.of(text.toString());
    }

    private record RequestTarget(String url, List<Map.Entry<String, String>> headers) {}

    private static RequestTarget requestUrls(String id, ProviderConfig cfg, String model) throws AttemptException {
        String key = apiKey(cfg);
        if (AiTypes.PROVIDER_GROQ.equals(id)) {
            return new RequestTarget(GROQ_BASE + "/chat/completions", List.of(
                    Map.entry("Authorization", "Bearer " + key),
                    Map.entry("Content-Type", "application/json")));
        }
        if (AiTypes.PROVIDER_GEMINI.equals(id)) {
            return new RequestTarget(GEMINI_BASE + "/models/" + model + ":generateContent", List.of(
                    Map.entry("x-goog-api-key", key),
                    Map.entry("Content-Type", "application/json")));
        }
        String base = baseUrl(id, cfg);
        if (base.isEmpty()) throw new AttemptException(new AttemptError.BadResponse());
        return new RequestTarget(base + "/chat/completions", List.of(
                Map.entry("Authorization", "Bearer " + key),
                Map.entry("Content-Type", "application/json")));
    }

    static JsonNode chatBody(String id, String model, String userPrompt) {
        if (AiTypes.PROVIDER_GEMINI.equals(id)) {
            ObjectNode root = AiConfig.JSON.createObjectNode();
            ObjectNode sys = root.putObject("systemInstruction");
            ArrayNode sysParts = sys.putArray("parts");
            sysParts.addObject().put("text", AiPrompt.SYSTEM_PROMPT);
            ArrayNode contents = root.putArray("contents");
            ObjectNode user = contents.addObject();
            user.put("role", "user");
            ArrayNode userParts = user.putArray("parts");
            userParts.addObject().put("text", userPrompt);
            ObjectNode gen = root.putObject("generationConfig");
            gen.put("temperature", 0.2);
            gen.put("maxOutputTokens", 400);
            gen.put("responseMimeType", "application/json");
            gen.putObject("thinkingConfig").put("thinkingBudget", 0);
            return root;
        }
        ObjectNode root = AiConfig.JSON.createObjectNode();
        root.put("model", model);
        ArrayNode messages = root.putArray("messages");
        messages.addObject().put("role", "system").put("content", AiPrompt.SYSTEM_PROMPT);
        messages.addObject().put("role", "user").put("content", userPrompt);
        root.put("temperature", 0.2);
        if (AiTypes.PROVIDER_GROQ.equals(id) && model != null && model.contains("gpt-oss")) {
            root.put("reasoning_effort", "low");
            root.put("max_completion_tokens", 800);
        } else {
            root.put("max_tokens", 400);
        }
        root.putObject("response_format").put("type", "json_object");
        return root;
    }

    public static String chat(
            HttpTransport transport,
            String id,
            ProviderConfig cfg,
            String model,
            String userPrompt,
            Duration timeout) throws AttemptException {
        RequestTarget target = requestUrls(id, cfg, model);
        HttpResponse response;
        try {
            response = transport.request(Method.POST, target.url(), target.headers(),
                    chatBody(id, model, userPrompt), timeout);
        } catch (TransportException e) {
            throw new AttemptException(mapTransport(e));
        }
        AttemptError err = statusError(response.status(), response.retryAfter());
        if (err != null) throw new AttemptException(err);
        Optional<String> text = AiTypes.PROVIDER_GEMINI.equals(id)
                ? parseGeminiText(response.body())
                : parseOpenAiText(response.body());
        if (text.isEmpty()) throw new AttemptException(new AttemptError.BadResponse());
        return text.get();
    }

    public static List<String> listModels(
            HttpTransport transport,
            String id,
            ProviderConfig cfg,
            Duration timeout) throws AttemptException {
        String base = baseUrl(id, cfg);
        if (base.isEmpty()) throw new AttemptException(new AttemptError.BadResponse());
        List<Map.Entry<String, String>> headers;
        if (AiTypes.PROVIDER_GEMINI.equals(id)) {
            headers = List.of(Map.entry("x-goog-api-key", apiKey(cfg)));
        } else {
            headers = List.of(Map.entry("Authorization", "Bearer " + apiKey(cfg)));
        }
        HttpResponse response;
        try {
            response = transport.request(Method.GET, base + "/models", headers, null, timeout);
        } catch (TransportException e) {
            throw new AttemptException(mapTransport(e));
        }
        AttemptError err = statusError(response.status(), response.retryAfter());
        if (err != null) throw new AttemptException(err);
        return AiTypes.PROVIDER_GEMINI.equals(id)
                ? parseGeminiModels(response.body())
                : parseOpenAiModels(response.body());
    }
}
