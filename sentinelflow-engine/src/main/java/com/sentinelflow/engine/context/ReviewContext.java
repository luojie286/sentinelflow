package com.sentinelflow.engine.context;

import com.sentinelflow.domain.enums.DecisionSource;
import com.sentinelflow.domain.enums.TaskStatus;
import com.sentinelflow.domain.model.ReviewPayload;
import com.sentinelflow.llm.model.LlmGatewayResult;
import com.sentinelflow.llm.model.LlmReviewDecision;
import lombok.Data;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Request-scoped LiteFlow context isolated per execution slot.
 * Parallel WHEN nodes write strictly to disjoint volatile fields.
 */
@Data
public class ReviewContext {
    // Immutable task identity & input
    private String taskId;
    private Integer taskVersion;
    private Integer retryCount;
    private String contentHash;
    private ReviewPayload payload;

    // Node 1: rulePreFilterNode
    private volatile boolean ruleHit;
    private volatile String ruleDecision; // APPROVED | REJECTED
    private volatile String ruleReason;
    private final List<String> matchedRuleKeywords = new CopyOnWriteArrayList<>();

    // Node 2 (parallel WHEN): merchantCreditNode
    private volatile Double merchantCreditScore = 0.80;
    private volatile String merchantTier = "STANDARD";

    // Node 2 (parallel WHEN): categoryRuleNode
    private volatile boolean highRiskCategory;
    private volatile String categoryPolicy = "NORMAL_POLICY";

    // Node 2 (parallel WHEN): cacheCheckNode
    private volatile boolean cacheHit;
    private volatile LlmReviewDecision cachedDecision;

    // Node 3: llmGatewayNode
    private volatile LlmGatewayResult llmResult;
    private volatile boolean llmDegraded;
    private volatile String llmDegradeReason;

    // Node 4: arbitrateNode / fastDecisionNode
    private volatile TaskStatus finalStatus;
    private volatile DecisionSource decisionSource;
    private volatile BigDecimal finalRiskScore;
    private volatile String finalReason;
}
