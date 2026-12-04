package com.dac.threatdetector.core.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dac.threatdetector.core.model.RiskLevel;
import com.dac.threatdetector.core.model.RuleHit;
import com.dac.threatdetector.core.model.Verdict;
import java.util.List;
import org.junit.jupiter.api.Test;

class MessageRulesTest {

    @Test
    void directPasswordRequestIsHighRisk() {
        assertCredentialRequestIsHighRisk("Please enter your password to continue.");
    }

    @Test
    void directOtpRequestIsHighRisk() {
        assertCredentialRequestIsHighRisk("Share your OTP to verify your account.");
    }

    @Test
    void directPinRequestIsHighRisk() {
        assertCredentialRequestIsHighRisk("Please provide your PIN.");
    }

    @Test
    void neutralPasswordMentionDoesNotTriggerCredentialRequestRule() {
        List<RuleHit> hits = MessageRules.evaluate(
                "Our password policy requires at least twelve characters.");
        assertTrue(hits.stream().noneMatch(hit -> "credential_request".equals(hit.id())));
    }

    private static void assertCredentialRequestIsHighRisk(String message) {
        List<RuleHit> hits = MessageRules.evaluate(message);
        assertTrue(hits.stream().anyMatch(hit -> "credential_request".equals(hit.id())));
        Verdict.Assessed verdict = Scorer.scoreHits(hits);
        assertEquals(RiskLevel.HIGH, verdict.level());
    }
}
