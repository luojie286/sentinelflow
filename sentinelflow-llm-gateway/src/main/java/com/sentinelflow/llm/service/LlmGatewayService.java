package com.sentinelflow.llm.service;

import com.sentinelflow.llm.chain.LlmFilter;
import com.sentinelflow.llm.chain.LlmFilterChain;
import com.sentinelflow.llm.chain.LlmFilterContext;
import com.sentinelflow.llm.model.LlmGatewayResult;
import com.sentinelflow.llm.model.LlmReviewRequest;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;

@Service
public class LlmGatewayService {

    private final List<LlmFilter> orderedFilters;

    public LlmGatewayService(List<LlmFilter> filters) {
        this.orderedFilters = filters.stream()
                .sorted(Comparator.comparingInt(LlmFilter::order))
                .toList();
    }

    public LlmGatewayResult evaluate(LlmReviewRequest request) {
        LlmFilterContext context = new LlmFilterContext(request);
        LlmFilterChain chain = new LlmFilterChain(orderedFilters);
        return chain.next(context);
    }
}
