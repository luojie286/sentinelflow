package com.sentinelflow.llm.model;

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
public class LlmReviewRequest {
    private String taskId;
    private String bizType;
    private String category;
    private String content;
    private String contentHash;
    private Double merchantCreditScore;
    private String categoryPolicy;
    @Builder.Default
    private Map<String, Object> faultFlags = new HashMap<>();
}
