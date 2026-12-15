package com.sentinelflow.llm.chain;

import com.sentinelflow.llm.model.LlmGatewayResult;

import java.util.List;

public class LlmFilterChain {
    private final List<LlmFilter> filters;
    private int index = 0;

    public LlmFilterChain(List<LlmFilter> filters) {
        this.filters = filters;
    }

    public LlmGatewayResult next(LlmFilterContext context) {
        if (index >= filters.size()) {
            throw new IllegalStateException("LlmFilterChain exhausted without terminal execution filter");
        }
        LlmFilter current = filters.get(index++);
        return current.doFilter(context, this);
    }
}
