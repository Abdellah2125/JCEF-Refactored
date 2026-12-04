package com.dac.threatdetector.core.service;

import com.dac.threatdetector.core.error.ThreatException;
import com.dac.threatdetector.core.model.RuleHit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Local heuristic message rules for suspicious messages and embedded links. */
public final class MessageRules {

    /** Fires when any phrase occurs in the lowercased message. */
    private record PhraseRule(List<String> phrases, String id, String description, int points) {
        boolean matches(String lower) {
            return phrases.stream().anyMatch(lower::contains);
        }
    }

    private static final List<PhraseRule> PHRASE_RULES = List.of(
            new PhraseRule(List.of(
                    "within 24 hours", "immediately", "urgent", "24 hours", "asap", "act now"),
                    "urgency_language",
                    "Urgent time window or pressure tactic detected", 2),
            new PhraseRule(List.of(
                    "prevent suspension", "suspend", "locked", "terminated", "restricted",
                    "unauthorized activity"),
                    "suspension_threat",
                    "Account suspension threat or penalty warning", 3),
            new PhraseRule(List.of(
                    "review your", "click here", "confirm", "action required", "log in to",
                    "update your"),
                    "action_request",
                    "Vague or unsolicited action request", 1),
            new PhraseRule(List.of("account", "security settings", "credentials"),
                    "account_reference",
                    "Message references user account or security credentials", 1),
            // Direct requests for authentication secrets are high-risk indicators.
            // Keep these phrases specific to an instruction/request to reduce false positives.
            new PhraseRule(List.of(
                    "enter your password", "type your password", "input your password",
                    "provide your password", "send your password", "share your password",
                    "submit your password", "confirm your password", "verify your password",
                    "enter the password", "provide your credentials", "share your credentials",
                    "send your credentials", "enter your otp", "share your otp", "send your otp",
                    "provide your otp", "enter the otp", "enter your pin", "share your pin",
                    "send your pin", "provide your pin", "enter the pin",
                    "share your one-time password", "send your one-time password",
                    "provide your one-time password", "enter your verification code",
                    "share your verification code", "send your verification code",
                    "enter your security code", "share your security code"),
                    "credential_request",
                    "Direct request for a password, PIN, OTP, or authentication code", 5));

    private MessageRules() {
    }

    public static List<RuleHit> evaluate(String text) {
        List<RuleHit> hits = new ArrayList<>();
        String lower = text.toLowerCase(Locale.ROOT);

        for (PhraseRule rule : PHRASE_RULES) {
            if (rule.matches(lower)) {
                hits.add(new RuleHit(rule.id(), rule.description(), rule.points()));
            }
        }

        for (String word : splitWhitespace(text)) {
            if (word.startsWith("http://") || word.startsWith("https://")) {
                String cleanLink = trimTrailingPunctuation(word);
                try {
                    UrlInspector.ParsedUrl parsed = UrlInspector.parse(cleanLink);
                    for (RuleHit hit : UrlRules.evaluate(parsed)) {
                        hits.add(new RuleHit(
                                "embedded_" + hit.id(),
                                "Embedded URL: " + hit.description(),
                                hit.points()));
                    }
                } catch (ThreatException e) {
                    hits.add(new RuleHit("embedded_malformed_link",
                            "Contains unparseable or obfuscated embedded link", 3));
                }
            }
        }

        return hits;
    }

    private static String trimTrailingPunctuation(String word) {
        int end = word.length();
        while (end > 0) {
            char c = word.charAt(end - 1);
            if (c == '.' || c == ',' || c == ';' || c == '!' || c == '?') {
                end--;
            } else {
                break;
            }
        }
        return word.substring(0, end);
    }

    /** Rust split_whitespace uses Unicode whitespace; Character covers the same intent. */
    private static List<String> splitWhitespace(String text) {
        List<String> words = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                if (!current.isEmpty()) {
                    words.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (!current.isEmpty()) {
            words.add(current.toString());
        }
        return words;
    }
}
