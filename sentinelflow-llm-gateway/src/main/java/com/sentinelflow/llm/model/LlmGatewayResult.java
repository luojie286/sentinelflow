package com.sentinelflow.llm.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmGatewayResult {
    private LlmReviewDecision decision;
    private boolean fromCache;
    private boolean degraded;
    private String degradeReason;
    private String provider;
    private String modelName;
    private String promptVersion;
    private int promptTokens;
    private int completionTokens;
    private int latencyMs;
    private int attempts;
    private String maskedContent;
    private String rawResponse;
}
