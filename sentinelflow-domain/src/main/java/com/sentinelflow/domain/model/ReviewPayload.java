package com.sentinelflow.domain.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.HashMap;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReviewPayload {
    private String bizType;
    private String bizId;
    private String content;
    private String category;
    private String merchantId;
    private String riskLevel;
    private String callbackUrl;
    /**
     * Optional fault injection flags for live testing / workbench:
     * mockTimeout, mockBadJson, mockRateLimit, mockServerError, failAfterLlm
     */
    @Builder.Default
    private Map<String, Object> faultFlags = new HashMap<>();
}
