package com.sentinelflow.llm.chain;

import com.sentinelflow.llm.model.LlmGatewayResult;

public interface LlmFilter {
    int order();

    LlmGatewayResult doFilter(LlmFilterContext context, LlmFilterChain chain);
}
