package com.dac.threatdetector.core.ai;

import com.dac.threatdetector.core.ai.AiTypes.AiErrorException;
import com.dac.threatdetector.core.ai.AiTypes.Finding;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/** Defensive parsing of provider replies plus the verdict-consistency guard. */
public final class AiParser {
    private AiParser() {}

    public record ParsedOverview(
            String headline,
            String summary,
            List<Finding> findings,
            String explanation,
            List<String> tips) {}

    private static AiErrorException bad(String message) {
        return AiErrorException.of("BadResponse", message);
    }

    private static String stripCodeFences(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (!trimmed.startsWith("```")) return trimmed;
        int nl = trimmed.indexOf('\n');
        String inner = nl >= 0 ? trimmed.substring(nl + 1) : "";
        String stripped = inner.trim();
        if (stripped.endsWith("```")) {
            stripped = stripped.substring(0, stripped.length() - 3);
        }
        return stripped.trim();
    }

    private static String stripHtml(String text) {
        String s = text == null ? "" : text;
        StringBuilder out = new StringBuilder(s.length());
        boolean inTag = false;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (inTag) {
                if (cp == '>') inTag = false;
            } else if (cp == '<') {
                inTag = true;
            } else {
                out.appendCodePoint(cp);
            }
        }
        return out.toString();
    }

    private static String clean(String text, int max) {
        String withoutHtml = stripHtml(text);
        StringBuilder noControl = new StringBuilder(withoutHtml.length());
        for (int i = 0; i < withoutHtml.length(); ) {
            int cp = withoutHtml.codePointAt(i);
            i += Character.charCount(cp);
            if (!Character.isISOControl(cp) || Character.isWhitespace(cp)) {
                noControl.appendCodePoint(cp);
            }
        }
        String collapsed = collapseWhitespace(noControl.toString());
        return truncateChars(collapsed, max);
    }

    private static String collapseWhitespace(String text) {
        String s = text == null ? "" : text;
        StringBuilder out = new StringBuilder(s.length());
        boolean inWs = false;
        boolean hasAny = false;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp)) {
                if (hasAny) inWs = true;
            } else {
                if (inWs) {
                    out.append(' ');
                    inWs = false;
                }
                out.appendCodePoint(cp);
                hasAny = true;
            }
        }
        return out.toString();
    }

    private static String truncateChars(String text, int max) {
        String s = text == null ? "" : text;
        int len = s.codePointCount(0, s.length());
        if (len <= max) return s;
        int end = s.offsetByCodePoints(0, max);
        return s.substring(0, end);
    }

    private static String textOf(JsonNode value, String key) {
        if (value == null || key == null) return "";
        JsonNode node = value.get(key);
        if (node == null || !node.isTextual()) return "";
        return node.asText();
    }

    /** Parses the provider reply, ignoring extra keys and tolerating code fences. */
    public static ParsedOverview parseOverview(String raw) {
        String text = stripCodeFences(raw);
        int start = text.indexOf('{');
        if (start < 0) throw bad("The AI answer was not valid JSON.");
        int end = text.lastIndexOf('}');
        if (end < 0) throw bad("The AI answer was not valid JSON.");
        if (end <= start) throw bad("The AI answer was not valid JSON.");
        JsonNode value;
        try {
            value = AiConfig.JSON.readTree(text.substring(start, end + 1));
        } catch (Exception e) {
            throw bad("The AI answer was not valid JSON.");
        }
        if (value == null || !value.isObject()) throw bad("The AI answer was not valid JSON.");

        String headline = clean(textOf(value, "headline"), 60);
        String summary = clean(textOf(value, "summary"), 140);
        String explanation = clean(textOf(value, "explanation"), 400);
        if (headline.isEmpty() || summary.isEmpty() || explanation.isEmpty()) {
            throw bad("The AI answer was incomplete.");
        }

        List<Finding> findings = new ArrayList<>();
        JsonNode items = value.get("findings");
        if (items != null && items.isArray()) {
            int limit = Math.min(4, items.size());
            for (int i = 0; i < limit; i++) {
                JsonNode item = items.get(i);
                if (item == null || !item.isObject()) continue;
                String rawLevel = textOf(item, "level").trim().toLowerCase(java.util.Locale.ROOT);
                String level;
                switch (rawLevel) {
                    case "high" -> level = "high";
                    case "medium" -> level = "medium";
                    case "low" -> level = "low";
                    case "unverified", "not_verified" -> level = "unverified";
                    default -> {
                        continue;
                    }
                }
                String fText = clean(textOf(item, "text"), 90);
                if (!fText.isEmpty()) findings.add(new Finding(level, fText));
            }
        }

        List<String> tips = new ArrayList<>();
        JsonNode tipItems = value.get("tips");
        if (tipItems != null && tipItems.isArray()) {
            int limit = Math.min(3, tipItems.size());
            for (int i = 0; i < limit; i++) {
                JsonNode item = tipItems.get(i);
                if (item == null || !item.isTextual()) continue;
                String tip = clean(item.asText(), 100);
                if (!tip.isEmpty()) tips.add(tip);
            }
        }
        if (tips.isEmpty()) throw bad("The AI answer had no tips.");

        return new ParsedOverview(headline, summary, List.copyOf(findings), explanation, List.copyOf(tips));
    }

    private static boolean claimsRiskFree(String text) {
        String lower = (text == null ? "" : text).toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("no risk")
                || lower.contains("risk-free")
                || lower.contains("risk free")
                || lower.contains("zero risk")) {
            return true;
        }
        List<String> tokens = new ArrayList<>();
        StringBuilder token = new StringBuilder();
        for (int i = 0; i < lower.length(); ) {
            int cp = lower.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isLetterOrDigit(cp)) {
                token.appendCodePoint(cp);
            } else if (token.length() > 0) {
                tokens.add(token.toString());
                token.setLength(0);
            }
        }
        if (token.length() > 0) tokens.add(token.toString());
        for (int i = 0; i < tokens.size(); i++) {
            if ("safe".equals(tokens.get(i)) && (i == 0 || !"not".equals(tokens.get(i - 1)))) {
                return true;
            }
        }
        return false;
    }

    /** The provider may not call an item safe unless the verdict is Low + Verified. */
    public static void enforceConsistency(ParsedOverview overview, String riskLevel, String status) {
        if (overview == null) throw bad("The AI answer was incomplete.");
        boolean allowed = "low".equalsIgnoreCase(riskLevel) && "verified".equalsIgnoreCase(status);
        if (allowed) return;
        List<String> parts = new ArrayList<>();
        parts.add(overview.headline());
        parts.add(overview.summary());
        parts.add(overview.explanation());
        if (overview.findings() != null) for (Finding f : overview.findings()) if (f != null) parts.add(f.text());
        if (overview.tips() != null) for (String t : overview.tips()) parts.add(t);
        for (String part : parts) {
            if (claimsRiskFree(part)) {
                throw AiErrorException.of("Rejected", "The AI answer did not match the scanner verdict.");
            }
        }
    }
}
