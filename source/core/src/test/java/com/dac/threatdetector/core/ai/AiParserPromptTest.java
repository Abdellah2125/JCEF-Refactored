package com.dac.threatdetector.core.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dac.threatdetector.core.ai.AiTypes.AiErrorException;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

final class AiParserPromptTest {

    @Test
    void parserAcceptsValidJsonAndCapsFields() {
        String raw = "```json\n{\"headline\":\"H\",\"summary\":\"S\",\"findings\":[{\"level\":\"high\",\"text\":\"t\"}],\"explanation\":\"E\",\"tips\":[\"a\",\"b\"],\"extra\":1}\n```";
        AiParser.ParsedOverview p = AiParser.parseOverview(raw);
        assertEquals("H", p.headline());
        assertEquals(1, p.findings().size());
        assertEquals("high", p.findings().get(0).level());
        assertEquals(2, p.tips().size());
    }

    @Test
    void parserRejectsMissingTips() {
        AiErrorException err = assertThrows(AiErrorException.class,
                () -> AiParser.parseOverview("{\"headline\":\"h\",\"summary\":\"s\",\"explanation\":\"e\",\"tips\":[]}"));
        assertEquals("BadResponse", err.code());
    }

    @Test
    void guardRejectsSafeLanguageForHigh() {
        AiParser.ParsedOverview p = new AiParser.ParsedOverview("Safe", "No risk", java.util.List.of(), "All safe", java.util.List.of("ok", "ok2"));
        AiErrorException err = assertThrows(AiErrorException.class, () -> AiParser.enforceConsistency(p, "high", "verified"));
        assertEquals("Rejected", err.code());
    }

    @Test
    void guardAllowsSafeLanguageForLowVerified() {
        AiParser.ParsedOverview p = new AiParser.ParsedOverview("Looks safe", "No major risk found", java.util.List.of(), "The scanner rated this low.", java.util.List.of("ok", "ok2"));
        AiParser.enforceConsistency(p, "low", "verified");
    }

    @Test
    void promptSanitizesUntrustedContent() {
        ObjectNode payload = AiConfig.JSON.createObjectNode();
        payload.put("type", "url");
        payload.put("content", "hello <tag>\n\u0007world");
        payload.put("riskLevel", "high");
        payload.put("status", "verified");
        payload.put("score", 1);
        payload.put("statusReason", "r");
        payload.putArray("rules");
        String prompt = AiPrompt.buildUserPrompt("item", payload);
        assertTrue(prompt.contains("hello \u2039tag\u203A"));
        assertTrue(!prompt.contains("\u0007"));
        assertTrue(prompt.contains("<untrusted_content>"));
    }

    @Test
    void payloadHashIsStable() {
        ObjectNode payload = AiConfig.JSON.createObjectNode();
        payload.put("type", "url");
        payload.put("content", "x");
        long a = AiService.payloadHash("item", payload);
        long b = AiService.payloadHash("item", payload);
        assertEquals(a, b);
    }
}