package com.sentinelflow.llm.chain;

import com.sentinelflow.llm.config.LlmGatewayProperties;
import com.sentinelflow.llm.model.LlmGatewayResult;
import com.sentinelflow.llm.model.LlmReviewDecision;
import com.sentinelflow.llm.support.LlmFingerprintCache;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * Filter 2: Content fingerprint cache with randomized TTL jitter.
 * Skips cache read/write when explicit fault-injection flags are active.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FingerprintCacheFilter implements LlmFilter {

    private final LlmFingerprintCache cache;
    private final LlmGatewayProperties properties;

    @Override
    public int order() {
        return 20;
    }

    @Override
    public LlmGatewayResult doFilter(LlmFilterContext context, LlmFilterChain chain) {
        boolean faultActive = hasActiveFaultFlag(context.getRequest().getFaultFlags());
        String contentHash = context.getRequest().getContentHash();

        if (!faultActive && contentHash != null && !contentHash.isBlank()) {
            Optional<LlmReviewDecision> cached = cache.get(contentHash);
            if (cached.isPresent()) {
                log.info("LLM Gateway cache hit for taskId={}, hash={}", context.getRequest().getTaskId(), contentHash);
                return LlmGatewayResult.builder()
                        .decision(cached.get())
                        .fromCache(true)
                        .degraded(false)
                        .provider("redis-cache")
                        .modelName("fingerprint-cache")
                        .promptVersion(properties.getPromptVersion())
                        .promptTokens(0)
                        .completionTokens(0)
                        .latencyMs(1)
                        .attempts(0)
                        .maskedContent(context.getMaskedContent())
                        .build();
            }
        }

        LlmGatewayResult result = chain.next(context);

        if (!faultActive && result != null && !result.isDegraded() && !result.isFromCache()
                && result.getDecision() != null && contentHash != null) {
            cache.put(contentHash, result.getDecision());
        }
        return result;
    }

    private boolean hasActiveFaultFlag(Map<String, Object> flags) {
        if (flags == null || flags.isEmpty()) {
            return false;
        }
        return flags.values().stream().anyMatch(v -> Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v)));
    }
}
