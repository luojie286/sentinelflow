package com.sentinelflow.engine.node;

import com.fasterxml.jackson.core.type.TypeReference;
import com.sentinelflow.engine.context.ReviewContext;
import com.yomahub.liteflow.annotation.LiteflowComponent;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Parallel Feature Node B (runs on feature-io-pool): evaluates business category redline policies.
 */
@LiteflowComponent("categoryRuleNode")
public class CategoryRuleNode extends AbstractCheckpointedNode {

    private static final Set<String> HIGH_RISK_CATEGORIES = Set.of(
            "MEDICAL", "FINANCE", "SUPPLEMENT", "PHARMA", "INVESTMENT", "COSMETICS_RX"
    );

    @Override
    protected Object doProcess(ReviewContext ctx) {
        String category = ctx.getPayload().getCategory();
        String normalized = category == null ? "GENERAL" : category.trim().toUpperCase(Locale.ROOT);
        boolean highRisk = HIGH_RISK_CATEGORIES.contains(normalized)
                || "HIGH".equalsIgnoreCase(ctx.getPayload().getRiskLevel());
        String policy = highRisk
                ? "STRICT_REDLINE_MANUAL_GUARD"
                : "STANDARD_AUTO_ARBITRATION";

        ctx.setHighRiskCategory(highRisk);
        ctx.setCategoryPolicy(policy);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("category", normalized);
        out.put("highRiskCategory", highRisk);
        out.put("categoryPolicy", policy);
        return out;
    }

    @Override
    protected void restoreFromSnapshot(ReviewContext ctx, String outputJson) throws Exception {
        Map<String, Object> map = objectMapper.readValue(outputJson, new TypeReference<>() {});
        ctx.setHighRiskCategory(Boolean.TRUE.equals(map.get("highRiskCategory")));
        ctx.setCategoryPolicy(String.valueOf(map.getOrDefault("categoryPolicy", "STANDARD_AUTO_ARBITRATION")));
    }
}
