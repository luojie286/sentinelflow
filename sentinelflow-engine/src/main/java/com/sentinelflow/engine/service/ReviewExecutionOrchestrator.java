package com.sentinelflow.engine.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.domain.entity.ReviewTask;
import com.sentinelflow.domain.model.ReviewPayload;
import com.sentinelflow.domain.service.TaskStateMachineService;
import com.sentinelflow.engine.context.ReviewContext;
import com.yomahub.liteflow.core.FlowExecutor;
import com.yomahub.liteflow.flow.LiteflowResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewExecutionOrchestrator {

    public static final String CHAIN_NAME = "contentReviewChain";

    private final TaskStateMachineService stateMachineService;
    private final FlowExecutor flowExecutor;
    private final ObjectMapper objectMapper;

    @Value("${sentinelflow.task.lease-seconds:60}")
    private int leaseSeconds;

    /**
     * Claims task PENDING -> RUNNING with optimistic lock + lease,
     * executes LiteFlow DAG contentReviewChain, and returns execution outcome.
     */
    public ExecutionOutcome executeTask(String taskId) throws Exception {
        Optional<ReviewTask> claimedOpt = stateMachineService.tryClaimForExecution(taskId, leaseSeconds);
        if (claimedOpt.isEmpty()) {
            return ExecutionOutcome.skipped();
        }
        ReviewTask claimed = claimedOpt.get();
        ReviewPayload payload = objectMapper.readValue(claimed.getPayloadJson(), ReviewPayload.class);

        ReviewContext ctx = new ReviewContext();
        ctx.setTaskId(claimed.getTaskId());
        ctx.setTaskVersion(claimed.getVersion());
        ctx.setRetryCount(claimed.getRetryCount());
        ctx.setContentHash(claimed.getContentHash());
        ctx.setPayload(payload);

        log.info("Executing LiteFlow chain '{}' for taskId={}, version={}, retryCount={}",
                CHAIN_NAME, claimed.getTaskId(), claimed.getVersion(), claimed.getRetryCount());

        LiteflowResponse response = flowExecutor.execute2Resp(CHAIN_NAME, null, ctx);
        if (!response.isSuccess()) {
            Exception cause = response.getCause();
            if (cause != null) {
                throw cause;
            }
            throw new IllegalStateException("LiteFlow execution failed without exception: " + response.getMessage());
        }
        return ExecutionOutcome.completed(claimed.getVersion(), ctx);
    }

    public record ExecutionOutcome(boolean executed, Integer claimedVersion, ReviewContext context) {
        public static ExecutionOutcome skipped() {
            return new ExecutionOutcome(false, null, null);
        }

        public static ExecutionOutcome completed(Integer claimedVersion, ReviewContext ctx) {
            return new ExecutionOutcome(true, claimedVersion, ctx);
        }
    }
}
