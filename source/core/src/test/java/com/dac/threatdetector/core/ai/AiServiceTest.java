package com.dac.threatdetector.core.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dac.threatdetector.core.ai.AiTransport.HttpResponse;
import com.dac.threatdetector.core.ai.AiTransport.HttpTransport;
import com.dac.threatdetector.core.ai.AiTransport.Method;
import com.dac.threatdetector.core.ai.AiTransport.TransportException;
import com.dac.threatdetector.core.ai.AiTypes.AiErrorException;
import com.dac.threatdetector.core.ai.AiTypes.AiStatus;
import com.dac.threatdetector.core.ai.AiTypes.Overview;
import com.dac.threatdetector.core.ai.AiTypes.OverviewRequest;
import com.dac.threatdetector.core.ai.AiTypes.SettingsPatch;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class AiServiceTest {

    @TempDir Path temp;

    private static final class FakeTransport implements HttpTransport {
        final Queue<Object> replies = new ArrayDeque<>();
        int calls;
        @SuppressWarnings("unused") Method lastMethod;
        @SuppressWarnings("unused") String lastUrl;
        @SuppressWarnings("unused") JsonNode lastBody;
        @Override
        public HttpResponse request(Method method, String url, List<Map.Entry<String, String>> headers, JsonNode body, Duration timeout) throws TransportException {
            calls++;
            lastMethod = method;
            lastUrl = url;
            lastBody = body;
            if (replies.isEmpty()) throw new TransportException(AiTransport.TransportErrorKind.NETWORK, null);
            Object r = replies.remove();
            if (r instanceof TransportException te) throw te;
            return (HttpResponse) r;
        }
    }

    private static final class FakeClock implements AiService.Clock {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        long epochMillis = 1_767_000_000_000L;
        long day = 20000;
        int nanos = 123_000_000;
        @Override public Instant now() { return now; }
        @Override public long nowEpochMillis() { return epochMillis; }
        @Override public long epochDay() { return day; }
        @Override public int jitterNanos() { return nanos; }
    }

    private static AiService.Limits fastLimits() {
        return new AiService.Limits(Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ZERO, 100, 2, 30, 300);
    }

    private static OverviewRequest request(String content) {
        ObjectNode payload = AiConfig.JSON.createObjectNode();
        payload.put("type", "url");
        payload.put("content", content);
        payload.put("riskLevel", "high");
        payload.put("status", "verified");
        payload.put("score", 80);
        payload.put("statusReason", "test");
        payload.putArray("rules");
        return new OverviewRequest("item", payload);
    }

    private static HttpResponse okGroq(String content) {
        ObjectNode body = AiConfig.JSON.createObjectNode();
        var choices = body.putArray("choices");
        choices.addObject().putObject("message").put("content", content);
        return new HttpResponse(200, null, body);
    }

    private static HttpResponse okGemini(String content) {
        ObjectNode body = AiConfig.JSON.createObjectNode();
        var parts = body.putArray("candidates").addObject().putObject("content").putArray("parts");
        parts.addObject().put("text", content);
        return new HttpResponse(200, null, body);
    }

    private AiService service(FakeTransport fake, AiService.Limits limits, String... providers) {
        Path cfg = temp.resolve("ai-overview.json");
        AiService svc = new AiService(fake, cfg, limits, new FakeClock());
        svc.saveSettings(new SettingsPatch(null, null, null, null, true));
        for (String p : providers) {
            String model = AiTypes.PROVIDER_GROQ.equals(p) ? "openai/gpt-oss-120b"
                    : AiTypes.PROVIDER_GEMINI.equals(p) ? "gemini-3.1-flash-lite" : "custom-model";
            svc.saveSettings(new SettingsPatch(p, "k-" + p, null, model, null));
        }
        return svc;
    }

    @Test
    void statusDefaultsAndNoKeyError() {
        FakeTransport fake = new FakeTransport();
        AiService svc = new AiService(fake, temp.resolve("cfg.json"), fastLimits(), new FakeClock());
        AiStatus status = svc.getStatus();
        assertEquals(false, status.consentGiven());
        assertEquals(3, status.providers().size());
        AiErrorException err = assertThrows(AiErrorException.class, () -> svc.overview(request("x")));
        assertEquals("NoConsent", err.code());
    }

    @Test
    void failoverMovesToGeminiOn503() {
        FakeTransport fake = new FakeTransport();
        fake.replies.add(new HttpResponse(503, null, AiConfig.JSON.createObjectNode()));
        fake.replies.add(okGemini("{\"headline\":\"h\",\"summary\":\"s\",\"findings\":[],\"explanation\":\"e\",\"tips\":[\"a\",\"b\"]}"));
        AiService svc = service(fake, fastLimits(), AiTypes.PROVIDER_GROQ, AiTypes.PROVIDER_GEMINI);
        Overview out = svc.overview(request("hello"));
        assertEquals("gemini", out.provider());
        assertTrue(fake.calls >= 2);
    }

    @Test
    void unauthorizedMarksProviderInvalidKey() {
        FakeTransport fake = new FakeTransport();
        fake.replies.add(new HttpResponse(401, null, AiConfig.JSON.createObjectNode()));
        AiService svc = service(fake, fastLimits(), AiTypes.PROVIDER_GROQ);
        AiErrorException err = assertThrows(AiErrorException.class, () -> svc.overview(request("x")));
        assertEquals("Unauthorized", err.code());
        AiStatus status = svc.getStatus();
        assertEquals("invalid_key", status.providers().get(0).state());
    }

    @Test
    void cacheHitAvoidsSecondCall() {
        FakeTransport fake = new FakeTransport();
        fake.replies.add(okGroq("{\"headline\":\"h\",\"summary\":\"s\",\"findings\":[],\"explanation\":\"e\",\"tips\":[\"a\",\"b\"]}"));
        AiService svc = service(fake, fastLimits(), AiTypes.PROVIDER_GROQ);
        Overview a = svc.overview(request("same"));
        Overview b = svc.overview(request("same"));
        assertEquals(a.headline(), b.headline());
        assertEquals(1, fake.calls);
    }

    @Test
    void configIsPersisted() throws Exception {
        Path cfg = temp.resolve("ai-overview.json");
        FakeTransport fake = new FakeTransport();
        AiService svc = new AiService(fake, cfg, fastLimits(), new FakeClock());
        svc.saveSettings(new SettingsPatch(null, null, null, null, true));
        svc.saveSettings(new SettingsPatch(AiTypes.PROVIDER_GROQ, "secret-key", null, "openai/gpt-oss-120b", null));
        assertTrue(Files.exists(cfg));
        String text = Files.readString(cfg);
        assertTrue(text.contains("secret-key"));
        AiStatus status = svc.getStatus();
        assertEquals(true, status.consentGiven());
        assertNotNull(status.providers().get(0).keyHint());
    }
}