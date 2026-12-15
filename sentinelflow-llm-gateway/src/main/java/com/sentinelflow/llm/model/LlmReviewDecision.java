package com.sentinelflow.llm.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LlmReviewDecision {
    /**
     * APPROVE | REJECT | UNCERTAIN
     */
    private String decision;
    private Double riskScore;
    private Double confidence;
    @Builder.Default
    private List<String> violationTags = new ArrayList<>();
    private String reason;
}
