package com.sentinelflow.llm.chain;

import com.sentinelflow.llm.exception.RateLimitExceededException;
import com.sentinelflow.llm.model.LlmGatewayResult;
import com.sentinelflow.llm.support.RedisLuaRateLimiter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Filter 3: Cluster-wide atomic RPM/TPM rate limiting via Redis + Lua.
 * Rejections throw RateLimitExceededException so the MQ consumer applies delay backoff.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RedisLuaRateLimitFilter implements LlmFilter {

    private final RedisLuaRateLimiter rateLimiter;

    @Override
    public int order() {
        return 30;
    }

    @Override
    public LlmGatewayResult doFilter(LlmFilterContext context, LlmFilterChain chain) {
        int estTokens = context.getEstimatedTokens();
        boolean acquired = rateLimiter.tryAcquire("global", estTokens);
        if (!acquired) {
            log.warn("Cluster RPM/TPM rate limit exceeded for taskId={}, estTokens={}",
                    context.getRequest().getTaskId(), estTokens);
            throw new RateLimitExceededException("LLM cluster RPM/TPM quota exceeded; schedule delayed retry");
        }
        return chain.next(context);
    }
}
