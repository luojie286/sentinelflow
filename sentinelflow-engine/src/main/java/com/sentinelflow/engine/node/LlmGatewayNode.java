package com.sentinelflow.engine.node;

import com.sentinelflow.domain.enums.NodeStatus;
import com.sentinelflow.engine.context.ReviewContext;
import com.sentinelflow.llm.model.LlmGatewayResult;
import com.sentinelflow.llm.model.LlmReviewRequest;
import com.sentinelflow.llm.service.LlmGatewayService;
import com.yomahub.liteflow.annotation.LiteflowComponent;
import lombok.RequiredArgsConstructor;

import java.util.Map;

/**
 * Node 3: Controlled LLM Gateway invocation with checkpointing.
 * Once SUCCEEDED or DEGRADED, retries of downstream nodes will restore this snapshot
 * instead of re-calling and double-paying the LLM.
 */
@LiteflowComponent("llmGatewayNode")
@RequiredArgsConstructor
public class LlmGatewayNode extends AbstractCheckpointedNode {

    private final LlmGatewayService llmGatewayService;

    @Override
    protected Object doProcess(ReviewContext ctx) {
        LlmReviewRequest req = LlmReviewRequest.builder()
                .taskId(ctx.getTaskId())
                .bizType(ctx.getPayload().getBizType())
                .category(ctx.getPayload().getCategory())
                .content(ctx.getPayload().getContent())
                .contentHash(ctx.getContentHash())
                .merchantCreditScore(ctx.getMerchantCreditScore())
                .categoryPolicy(ctx.getCategoryPolicy())
                .faultFlags(ctx.getPayload().getFaultFlags())
                .build();

        LlmGatewayResult result = llmGatewayService.evaluate(req);
        ctx.setLlmResult(result);
        ctx.setLlmDegraded(result.isDegraded());
        ctx.setLlmDegradeReason(result.getDegradeReason());
        return result;
    }

    @Override
    protected void restoreFromSnapshot(ReviewContext ctx, String outputJson) throws Exception {
        LlmGatewayResult restored = objectMapper.readValue(outputJson, LlmGatewayResult.class);
        ctx.setLlmResult(restored);
        ctx.setLlmDegraded(restored.isDegraded());
        ctx.setLlmDegradeReason(restored.getDegradeReason());
    }

    @Override
    protected NodeStatus resolveNodeStatus(ReviewContext ctx) {
        return ctx.isLlmDegraded() ? NodeStatus.DEGRADED : NodeStatus.SUCCEEDED;
    }

    @Override
    protected String resolveNodeNote(ReviewContext ctx) {
        return ctx.isLlmDegraded() ? ctx.getLlmDegradeReason() : null;
    }

    @Override
    protected Object buildInputSnapshot(ReviewContext ctx) {
        return Map.of(
                "contentHash", ctx.getContentHash(),
                "merchantCreditScore", ctx.getMerchantCreditScore(),
                "categoryPolicy", ctx.getCategoryPolicy()
        );
    }
}
