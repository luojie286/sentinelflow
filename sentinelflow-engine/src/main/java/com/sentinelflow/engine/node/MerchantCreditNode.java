package com.sentinelflow.engine.node;

import com.fasterxml.jackson.core.type.TypeReference;
import com.sentinelflow.engine.context.ReviewContext;
import com.yomahub.liteflow.annotation.LiteflowComponent;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Parallel Feature Node A (runs on feature-io-pool): fetches merchant credit score and tier.
 */
@LiteflowComponent("merchantCreditNode")
public class MerchantCreditNode extends AbstractCheckpointedNode {

    @Override
    protected Object doProcess(ReviewContext ctx) {
        String merchantId = ctx.getPayload().getMerchantId();
        double score;
        String tier;

        if (merchantId == null || merchantId.isBlank()) {
            score = 0.78;
            tier = "STANDARD";
        } else {
            String upper = merchantId.toUpperCase(Locale.ROOT);
            if (upper.startsWith("M_VIP") || upper.startsWith("OFFICIAL")) {
                score = 0.96;
                tier = "VIP";
            } else if (upper.startsWith("M_RISK") || upper.startsWith("M_NEW")) {
                score = 0.35;
                tier = "HIGH_RISK";
            } else {
                score = 0.82;
                tier = "STANDARD";
            }
        }

        ctx.setMerchantCreditScore(score);
        ctx.setMerchantTier(tier);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("merchantId", merchantId == null ? "ANONYMOUS" : merchantId);
        out.put("merchantCreditScore", score);
        out.put("merchantTier", tier);
        return out;
    }

    @Override
    protected void restoreFromSnapshot(ReviewContext ctx, String outputJson) throws Exception {
        Map<String, Object> map = objectMapper.readValue(outputJson, new TypeReference<>() {});
        Object score = map.get("merchantCreditScore");
        if (score instanceof Number n) {
            ctx.setMerchantCreditScore(n.doubleValue());
        }
        ctx.setMerchantTier(String.valueOf(map.getOrDefault("merchantTier", "STANDARD")));
    }
}
