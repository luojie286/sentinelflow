package com.sentinelflow.engine.node;

import com.fasterxml.jackson.core.type.TypeReference;
import com.sentinelflow.domain.enums.DecisionSource;
import com.sentinelflow.domain.enums.TaskStatus;
import com.sentinelflow.domain.service.TaskStateMachineService;
import com.sentinelflow.engine.context.ReviewContext;
import com.yomahub.liteflow.annotation.LiteflowComponent;
import lombok.RequiredArgsConstructor;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Short-circuit terminal decision node when rulePreFilterNode reaches a deterministic verdict.
 */
@LiteflowComponent("fastDecisionNode")
@RequiredArgsConstructor
public class FastDecisionNode extends AbstractCheckpointedNode {

    private final TaskStateMachineService stateMachineService;

    @Override
    protected Object doProcess(ReviewContext ctx) {
        TaskStatus target = "REJECTED".equals(ctx.getRuleDecision())
                ? TaskStatus.REJECTED : TaskStatus.APPROVED;
        BigDecimal riskScore = target == TaskStatus.REJECTED
                ? new BigDecimal("0.9900") : new BigDecimal("0.0100");

        ctx.setFinalStatus(target);
        ctx.setDecisionSource(DecisionSource.RULE);
        ctx.setFinalRiskScore(riskScore);
        ctx.setFinalReason(ctx.getRuleReason());

        stateMachineService.completeFromRunning(
                ctx.getTaskId(),
                ctx.getTaskVersion(),
                target,
                DecisionSource.RULE,
                riskScore,
                ctx.getRuleReason()
        );

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("finalStatus", target.name());
        out.put("decisionSource", DecisionSource.RULE.name());
        out.put("riskScore", riskScore);
        out.put("reason", ctx.getRuleReason());
        return out;
    }

    @Override
    protected void restoreFromSnapshot(ReviewContext ctx, String outputJson) throws Exception {
        Map<String, Object> map = objectMapper.readValue(outputJson, new TypeReference<>() {});
        ctx.setFinalStatus(TaskStatus.valueOf((String) map.get("finalStatus")));
        ctx.setDecisionSource(DecisionSource.valueOf((String) map.get("decisionSource")));
        ctx.setFinalRiskScore(new BigDecimal(String.valueOf(map.get("riskScore"))));
        ctx.setFinalReason((String) map.get("reason"));
    }
}
