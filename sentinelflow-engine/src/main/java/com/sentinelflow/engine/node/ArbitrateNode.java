package com.sentinelflow.engine.node;

import com.fasterxml.jackson.core.type.TypeReference;
import com.sentinelflow.domain.enums.DecisionSource;
import com.sentinelflow.domain.enums.TaskStatus;
import com.sentinelflow.domain.service.TaskStateMachineService;
import com.sentinelflow.engine.context.ReviewContext;
import com.sentinelflow.engine.rule.DfaKeywordMatcher;
import com.sentinelflow.llm.model.LlmGatewayResult;
import com.sentinelflow.llm.model.LlmReviewDecision;
import com.yomahub.liteflow.annotation.LiteflowComponent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Node 4: Deterministic business arbitration layer.
 * Never blindly trusts LLM output — applies confidence bands, business redlines,
 * merchant credit overrides, and safe fallback on LLM degradation.
 */
@Slf4j
@LiteflowComponent("arbitrateNode")
@RequiredArgsConstructor
public class ArbitrateNode extends AbstractCheckpointedNode {

    private static final double HIGH_CONFIDENCE_THRESHOLD = 0.80;

    private final TaskStateMachineService stateMachineService;
    private final DfaKeywordMatcher matcher;

    @Override
    protected Object doProcess(ReviewContext ctx) {
        // Optional chaos hook for verifying checkpoint resume without re-calling LLM
        if (isFailAfterLlmOnFirstAttempt(ctx)) {
            throw new IllegalStateException("Injected crash after llmGatewayNode to verify checkpoint resume");
        }

        TaskStatus targetStatus;
        DecisionSource source;
        BigDecimal riskScore;
        String reason;

        if (ctx.isCacheHit() && ctx.getCachedDecision() != null) {
            ArbitrationOutcome outcome = arbitrateDecision(ctx, ctx.getCachedDecision(), DecisionSource.CACHE);
            targetStatus = outcome.status();
            source = outcome.source();
            riskScore = outcome.riskScore();
            reason = "[Cache] " + outcome.reason();
        } else if (ctx.isLlmDegraded() || ctx.getLlmResult() == null || ctx.getLlmResult().getDecision() == null) {
            // Degradation matrix (Section 6.4.4):
            // High-risk category or strengthened-rule hit -> MANUAL_REVIEW; low-risk clean -> strengthened RULE approve
            List<String> strengthenedHits = matcher.matchStrengthenedRules(ctx.getPayload().getContent());
            String degReason = ctx.getLlmDegradeReason() != null ? ctx.getLlmDegradeReason() : "LLM unavailable";
            if (ctx.isHighRiskCategory() || !strengthenedHits.isEmpty() || "HIGH_RISK".equals(ctx.getMerchantTier())) {
                targetStatus = TaskStatus.MANUAL_REVIEW;
                source = DecisionSource.RULE;
                riskScore = new BigDecimal("0.6500");
                reason = "[Degraded->Manual] " + degReason
                        + (strengthenedHits.isEmpty() ? " | high-risk guard" : " | strengthened rules hit: " + strengthenedHits);
            } else {
                targetStatus = TaskStatus.APPROVED;
                source = DecisionSource.RULE;
                riskScore = new BigDecimal("0.2000");
                reason = "[Degraded->StrengthenedRule] " + degReason + " | low-risk category passed strengthened rule guard";
            }
        } else {
            LlmGatewayResult gwResult = ctx.getLlmResult();
            DecisionSource rawSource = gwResult.isFromCache() ? DecisionSource.CACHE : DecisionSource.LLM;
            ArbitrationOutcome outcome = arbitrateDecision(ctx, gwResult.getDecision(), rawSource);
            targetStatus = outcome.status();
            source = outcome.source();
            riskScore = outcome.riskScore();
            reason = "[" + gwResult.getProvider() + "/" + gwResult.getModelName()
                    + ", attempts=" + gwResult.getAttempts() + "] " + outcome.reason();
        }

        ctx.setFinalStatus(targetStatus);
        ctx.setDecisionSource(source);
        ctx.setFinalRiskScore(riskScore);
        ctx.setFinalReason(reason);

        stateMachineService.completeFromRunning(
                ctx.getTaskId(),
                ctx.getTaskVersion(),
                targetStatus,
                source,
                riskScore,
                reason
        );

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("finalStatus", targetStatus.name());
        out.put("decisionSource", source.name());
        out.put("riskScore", riskScore);
        out.put("reason", reason);
        out.put("highRiskCategory", ctx.isHighRiskCategory());
        out.put("merchantTier", ctx.getMerchantTier());
        return out;
    }

    private ArbitrationOutcome arbitrateDecision(ReviewContext ctx, LlmReviewDecision d, DecisionSource source) {
        double rawRisk = d.getRiskScore() == null ? 0.5 : d.getRiskScore();
        double confidence = d.getConfidence() == null ? 0.5 : d.getConfidence();
        BigDecimal risk = BigDecimal.valueOf(rawRisk).setScale(4, RoundingMode.HALF_UP);
        String llmDecision = d.getDecision() == null ? "UNCERTAIN" : d.getDecision().toUpperCase();
        String baseReason = d.getReason() == null ? "" : d.getReason();

        // 1. Prompt injection / strengthened suspicious check never auto-approved blindly
        List<String> suspiciousHits = matcher.matchStrengthenedRules(ctx.getPayload().getContent());
        if ("APPROVE".equals(llmDecision) && !suspiciousHits.isEmpty()) {
            return new ArbitrationOutcome(
                    TaskStatus.MANUAL_REVIEW,
                    source,
                    risk.max(new BigDecimal("0.6000")),
                    "Hard-rule redline overrode LLM APPROVE (matched: " + suspiciousHits + ") | LLM: " + baseReason
            );
        }

        // 2. High-risk category redline (medical / finance / supplement): never auto-approve unless VIP & ultra-confident
        if (ctx.isHighRiskCategory() && "APPROVE".equals(llmDecision)) {
            boolean vipUltraSafe = "VIP".equals(ctx.getMerchantTier()) && confidence >= 0.95 && rawRisk <= 0.05;
            if (!vipUltraSafe) {
                return new ArbitrationOutcome(
                        TaskStatus.MANUAL_REVIEW,
                        source,
                        risk,
                        "High-risk category (" + ctx.getPayload().getCategory() + ") redline requires manual review | LLM: " + baseReason
                );
            }
        }

        // 3. Low confidence or UNCERTAIN or borderline score -> MANUAL_REVIEW
        if ("UNCERTAIN".equals(llmDecision)
                || confidence < HIGH_CONFIDENCE_THRESHOLD
                || (rawRisk >= 0.40 && rawRisk <= 0.75)) {
            return new ArbitrationOutcome(
                    TaskStatus.MANUAL_REVIEW,
                    source,
                    risk,
                    String.format("Confidence=%.2f / Risk=%.2f fell in manual-review band | LLM: %s",
                            confidence, rawRisk, baseReason)
            );
        }

        // 4. High-confidence REJECT
        if ("REJECT".equals(llmDecision) || rawRisk > 0.75) {
            return new ArbitrationOutcome(
                    TaskStatus.REJECTED,
                    source,
                    risk,
                    String.format("High-confidence reject (conf=%.2f, tags=%s) | %s",
                            confidence, d.getViolationTags(), baseReason)
            );
        }

        // 5. High-confidence APPROVE (low-risk merchant check)
        if ("HIGH_RISK".equals(ctx.getMerchantTier()) && rawRisk > 0.25) {
            return new ArbitrationOutcome(
                    TaskStatus.MANUAL_REVIEW,
                    source,
                    risk,
                    "High-risk merchant tier triggered manual review guard | LLM: " + baseReason
            );
        }

        return new ArbitrationOutcome(
                TaskStatus.APPROVED,
                source,
                risk,
                String.format("High-confidence approve (conf=%.2f) | %s", confidence, baseReason)
        );
    }

    @Override
    protected void restoreFromSnapshot(ReviewContext ctx, String outputJson) throws Exception {
        Map<String, Object> map = objectMapper.readValue(outputJson, new TypeReference<>() {});
        ctx.setFinalStatus(TaskStatus.valueOf((String) map.get("finalStatus")));
        ctx.setDecisionSource(DecisionSource.valueOf((String) map.get("decisionSource")));
        ctx.setFinalRiskScore(new BigDecimal(String.valueOf(map.get("riskScore"))));
        ctx.setFinalReason((String) map.get("reason"));
    }

    private boolean isFailAfterLlmOnFirstAttempt(ReviewContext ctx) {
        if (ctx.getRetryCount() != null && ctx.getRetryCount() > 0) {
            return false;
        }
        Map<String, Object> flags = ctx.getPayload().getFaultFlags();
        if (flags == null) {
            return false;
        }
        Object val = flags.get("failAfterLlm");
        return Boolean.TRUE.equals(val) || "true".equalsIgnoreCase(String.valueOf(val));
    }

    private record ArbitrationOutcome(TaskStatus status, DecisionSource source, BigDecimal riskScore, String reason) {
    }
}
