package com.sentinelflow.engine.node;

import com.fasterxml.jackson.core.type.TypeReference;
import com.sentinelflow.engine.context.ReviewContext;
import com.sentinelflow.engine.rule.DfaKeywordMatcher;
import com.yomahub.liteflow.annotation.LiteflowComponent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Node 1: Millisecond deterministic rule pre-filter (DFA blacklist + official whitelist).
 * Short-circuits ~60% of clear violations / safe whitelisted traffic without invoking LLM.
 */
@Slf4j
@LiteflowComponent("rulePreFilterNode")
@RequiredArgsConstructor
public class RulePreFilterNode extends AbstractCheckpointedNode {

    private final DfaKeywordMatcher matcher;

    @Override
    protected Object doProcess(ReviewContext ctx) {
        String content = ctx.getPayload().getContent();
        String category = ctx.getPayload().getCategory();

        List<String> blacklistHits = matcher.matchHardBlacklist(content);
        if (!blacklistHits.isEmpty()) {
            ctx.setRuleHit(true);
            ctx.setRuleDecision("REJECTED");
            ctx.getMatchedRuleKeywords().addAll(blacklistHits);
            ctx.setRuleReason("DFA hard blacklist matched: " + String.join(", ", blacklistHits));
        } else if (matcher.isWhitelistedSafe(content, category) && !hasFaultFlags(ctx)) {
            ctx.setRuleHit(true);
            ctx.setRuleDecision("APPROVED");
            ctx.setRuleReason("Whitelisted official brand safe pattern matched (short-circuit)");
        } else {
            ctx.setRuleHit(false);
            ctx.setRuleDecision(null);
            ctx.setRuleReason("No deterministic short-circuit hit; routing to deep semantic review");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ruleHit", ctx.isRuleHit());
        out.put("ruleDecision", ctx.getRuleDecision());
        out.put("ruleReason", ctx.getRuleReason());
        out.put("matchedKeywords", List.copyOf(ctx.getMatchedRuleKeywords()));
        return out;
    }

    @Override
    @SuppressWarnings("unchecked")
    protected void restoreFromSnapshot(ReviewContext ctx, String outputJson) throws Exception {
        Map<String, Object> map = objectMapper.readValue(outputJson, new TypeReference<>() {});
        ctx.setRuleHit(Boolean.TRUE.equals(map.get("ruleHit")));
        ctx.setRuleDecision((String) map.get("ruleDecision"));
        ctx.setRuleReason((String) map.get("ruleReason"));
        Object kw = map.get("matchedKeywords");
        if (kw instanceof List<?> list) {
            ctx.getMatchedRuleKeywords().clear();
            list.forEach(item -> ctx.getMatchedRuleKeywords().add(String.valueOf(item)));
        }
    }

    @Override
    protected Object buildInputSnapshot(ReviewContext ctx) {
        return Map.of(
                "category", String.valueOf(ctx.getPayload().getCategory()),
                "contentLength", ctx.getPayload().getContent() == null ? 0 : ctx.getPayload().getContent().length()
        );
    }

    private boolean hasFaultFlags(ReviewContext ctx) {
        Map<String, Object> flags = ctx.getPayload().getFaultFlags();
        return flags != null && flags.values().stream()
                .anyMatch(v -> Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v)));
    }
}
