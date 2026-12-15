package com.sentinelflow.engine.node;

import com.fasterxml.jackson.core.type.TypeReference;
import com.sentinelflow.engine.context.ReviewContext;
import com.sentinelflow.llm.model.LlmReviewDecision;
import com.sentinelflow.llm.support.LlmFingerprintCache;
import com.yomahub.liteflow.annotation.LiteflowComponent;
import lombok.RequiredArgsConstructor;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Parallel Feature Node C (runs on feature-io-pool): checks Redis content-fingerprint cache
 * to bypass LLM invocation for identical normalized content.
 */
@LiteflowComponent("cacheCheckNode")
@RequiredArgsConstructor
public class CacheCheckNode extends AbstractCheckpointedNode {

    private final LlmFingerprintCache cache;

    @Override
    protected Object doProcess(ReviewContext ctx) {
        boolean faultActive = hasActiveFaultFlag(ctx.getPayload().getFaultFlags());
        Optional<LlmReviewDecision> cached = faultActive
                ? Optional.empty()
                : cache.get(ctx.getContentHash());

        if (cached.isPresent()) {
            ctx.setCacheHit(true);
            ctx.setCachedDecision(cached.get());
        } else {
            ctx.setCacheHit(false);
            ctx.setCachedDecision(null);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cacheHit", ctx.isCacheHit());
        out.put("contentHash", ctx.getContentHash());
        if (cached.isPresent()) {
            out.put("cachedDecision", cached.get());
        }
        return out;
    }

    @Override
    protected void restoreFromSnapshot(ReviewContext ctx, String outputJson) throws Exception {
        Map<String, Object> map = objectMapper.readValue(outputJson, new TypeReference<>() {});
        boolean hit = Boolean.TRUE.equals(map.get("cacheHit"));
        ctx.setCacheHit(hit);
        if (hit && map.get("cachedDecision") != null) {
            LlmReviewDecision decision = objectMapper.convertValue(map.get("cachedDecision"), LlmReviewDecision.class);
            ctx.setCachedDecision(decision);
        }
    }

    private boolean hasActiveFaultFlag(Map<String, Object> flags) {
        if (flags == null || flags.isEmpty()) {
            return false;
        }
        return flags.values().stream()
                .anyMatch(v -> Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v)));
    }
}
