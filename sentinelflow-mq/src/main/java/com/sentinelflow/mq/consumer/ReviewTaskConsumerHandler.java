package com.sentinelflow.mq.consumer;

import com.sentinelflow.domain.entity.ReviewTask;
import com.sentinelflow.domain.enums.TaskStatus;
import com.sentinelflow.domain.mapper.ReviewTaskMapper;
import com.sentinelflow.domain.service.TaskStateMachineService;
import com.sentinelflow.domain.util.TraceContext;
import com.sentinelflow.engine.service.ReviewExecutionOrchestrator;
import com.sentinelflow.llm.exception.RateLimitExceededException;
import com.sentinelflow.mq.config.MqProperties;
import com.sentinelflow.mq.model.ReviewTaskMessage;
import com.sentinelflow.mq.producer.ReviewMqProducer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Shared idempotent consumer handler invoked by RocketMQ fast/slow/DLQ consumers
 * (and in-memory test broker). Implements exponential delay backoff and zero-loss DLQ fallback.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewTaskConsumerHandler {

    private final ReviewExecutionOrchestrator orchestrator;
    private final TaskStateMachineService stateMachineService;
    private final ReviewTaskMapper reviewTaskMapper;
    private final ReviewMqProducer mqProducer;
    private final MqProperties properties;

    public void handleReviewMessage(ReviewTaskMessage msg, String sourceTopic) {
        try {
            if (msg.getTraceId() != null && !msg.getTraceId().isBlank()) {
                TraceContext.set(msg.getTraceId());
            } else {
                TraceContext.getOrCreate();
            }
            log.info("Consumed review message: topic={}, taskId={}, attempt={}",
                    sourceTopic, msg.getTaskId(), msg.getRetryAttempt());
            orchestrator.executeTask(msg.getTaskId());
        } catch (Exception ex) {
            handleExecutionFailure(msg, ex);
        } finally {
            TraceContext.clear();
        }
    }

    public void handleDlqMessage(ReviewTaskMessage msg) {
        try {
            if (msg.getTraceId() != null && !msg.getTraceId().isBlank()) {
                TraceContext.set(msg.getTraceId());
            } else {
                TraceContext.getOrCreate();
            }
            String reason = "[DLQ Alert->ManualReview] Exhausted retries (" + msg.getRetryAttempt()
                    + "): " + (msg.getLastError() == null ? "Unknown error" : msg.getLastError());
            boolean updated = stateMachineService.markDlqFallback(msg.getTaskId(), TaskStatus.MANUAL_REVIEW, reason);
            log.error("[ALERT][DLQ] Task moved to MANUAL_REVIEW fallback: taskId={}, updated={}, reason={}",
                    msg.getTaskId(), updated, reason);
        } finally {
            TraceContext.clear();
        }
    }

    private void handleExecutionFailure(ReviewTaskMessage msg, Exception ex) {
        boolean isRateLimit = isCausedBy(ex, RateLimitExceededException.class);
        ReviewTask task = reviewTaskMapper.findByTaskId(msg.getTaskId());
        if (task == null) {
            log.warn("Task disappeared while handling failure: taskId={}", msg.getTaskId());
            return;
        }
        if (!TaskStatus.RUNNING.name().equals(task.getStatus())) {
            log.info("Task {} already moved out of RUNNING (status={}), skipping retry handling",
                    task.getTaskId(), task.getStatus());
            return;
        }

        int nextRetry = (task.getRetryCount() == null ? 0 : task.getRetryCount()) + 1;
        String errMsg = (isRateLimit ? "[RateLimited] " : "[ExecutionError] ") + ex.getMessage();
        msg.setLastError(errMsg);

        if (nextRetry <= properties.getMaxRetries()) {
            boolean requeued = stateMachineService.requeueRunningToPending(
                    task.getTaskId(), task.getVersion(), nextRetry, errMsg, false);
            if (requeued) {
                try {
                    mqProducer.sendDelayedRetry(msg, nextRetry);
                } catch (Exception sendEx) {
                    log.error("Failed to send delayed retry to MQ for taskId={}, leaving for lease/outbox recovery",
                            task.getTaskId(), sendEx);
                }
            }
        } else {
            log.warn("Task {} exceeded maxRetries ({}), routing to DLQ", task.getTaskId(), properties.getMaxRetries());
            msg.setRetryAttempt(nextRetry);
            try {
                mqProducer.sendToDlq(msg);
            } catch (Exception dlqEx) {
                log.error("Failed to send task {} to DLQ; applying direct fallback", task.getTaskId(), dlqEx);
                stateMachineService.markDlqFallback(task.getTaskId(), TaskStatus.MANUAL_REVIEW, errMsg);
            }
        }
    }

    private boolean isCausedBy(Throwable t, Class<? extends Throwable> target) {
        Throwable curr = t;
        while (curr != null) {
            if (target.isInstance(curr)) {
                return true;
            }
            curr = curr.getCause();
        }
        return false;
    }
}
