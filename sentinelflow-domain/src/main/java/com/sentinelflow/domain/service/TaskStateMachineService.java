package com.sentinelflow.domain.service;

import com.sentinelflow.domain.entity.ReviewTask;
import com.sentinelflow.domain.enums.DecisionSource;
import com.sentinelflow.domain.enums.OutboxEventType;
import com.sentinelflow.domain.enums.TaskStatus;
import com.sentinelflow.domain.exception.IllegalStateTransitionException;
import com.sentinelflow.domain.exception.OptimisticLockConflictException;
import com.sentinelflow.domain.exception.TaskNotFoundException;
import com.sentinelflow.domain.mapper.ReviewTaskMapper;
import com.sentinelflow.domain.model.TaskSseEvent;
import com.sentinelflow.domain.port.TaskEventPublisher;
import com.sentinelflow.domain.util.TraceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Slf4j
@Service
public class TaskStateMachineService {

    private static final Map<TaskStatus, Set<TaskStatus>> ALLOWED_TRANSITIONS = new EnumMap<>(TaskStatus.class);

    static {
        ALLOWED_TRANSITIONS.put(TaskStatus.PENDING, EnumSet.of(TaskStatus.RUNNING));
        ALLOWED_TRANSITIONS.put(TaskStatus.RUNNING, EnumSet.of(
                TaskStatus.APPROVED,
                TaskStatus.REJECTED,
                TaskStatus.MANUAL_REVIEW,
                TaskStatus.PENDING,
                TaskStatus.FAILED
        ));
        ALLOWED_TRANSITIONS.put(TaskStatus.MANUAL_REVIEW, EnumSet.of(
                TaskStatus.APPROVED,
                TaskStatus.REJECTED
        ));
        ALLOWED_TRANSITIONS.put(TaskStatus.APPROVED, EnumSet.noneOf(TaskStatus.class));
        ALLOWED_TRANSITIONS.put(TaskStatus.REJECTED, EnumSet.noneOf(TaskStatus.class));
        ALLOWED_TRANSITIONS.put(TaskStatus.FAILED, EnumSet.noneOf(TaskStatus.class));
    }

    private final ReviewTaskMapper reviewTaskMapper;
    private final OutboxService outboxService;
    private final ObjectProvider<TaskEventPublisher> eventPublisherProvider;

    public TaskStateMachineService(ReviewTaskMapper reviewTaskMapper,
                                   OutboxService outboxService,
                                   ObjectProvider<TaskEventPublisher> eventPublisherProvider) {
        this.reviewTaskMapper = reviewTaskMapper;
        this.outboxService = outboxService;
        this.eventPublisherProvider = eventPublisherProvider;
    }

    public boolean canTransition(TaskStatus from, TaskStatus to) {
        return ALLOWED_TRANSITIONS.getOrDefault(from, EnumSet.noneOf(TaskStatus.class)).contains(to);
    }

    /**
     * Atomically claims a PENDING task for execution with a lease timeout.
     */
    @Transactional(rollbackFor = Exception.class)
    public Optional<ReviewTask> tryClaimForExecution(String taskId, int leaseSeconds) {
        ReviewTask task = reviewTaskMapper.findByTaskId(taskId);
        if (task == null) {
            return Optional.empty();
        }
        TaskStatus current = TaskStatus.valueOf(task.getStatus());
        if (current != TaskStatus.PENDING) {
            log.info("Skip claiming taskId={} because current status is {}", taskId, current);
            return Optional.empty();
        }
        LocalDateTime leaseExpire = LocalDateTime.now().plusSeconds(leaseSeconds);
        int rows = reviewTaskMapper.casTransition(
                taskId,
                TaskStatus.PENDING.name(),
                TaskStatus.RUNNING.name(),
                task.getVersion(),
                leaseExpire,
                null,
                null,
                null,
                task.getRetryCount()
        );
        if (rows == 0) {
            log.info("Optimistic lock lost while claiming taskId={} version={}", taskId, task.getVersion());
            return Optional.empty();
        }
        ReviewTask claimed = reviewTaskMapper.findByTaskId(taskId);
        publishStatusEvent(claimed, "TASK_STATUS_CHANGED");
        return Optional.of(claimed);
    }

    /**
     * Transitions a RUNNING task to APPROVED, REJECTED, MANUAL_REVIEW, or FAILED.
     * If terminal and callbackUrl is present, atomically records RESULT_CALLBACK outbox event.
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean completeFromRunning(String taskId,
                                       Integer expectedVersion,
                                       TaskStatus targetStatus,
                                       DecisionSource decisionSource,
                                       BigDecimal riskScore,
                                       String reason) {
        validateTransition(TaskStatus.RUNNING, targetStatus);
        ReviewTask existing = reviewTaskMapper.findByTaskId(taskId);
        if (existing == null) {
            throw new TaskNotFoundException(taskId);
        }
        int rows = reviewTaskMapper.casTransition(
                taskId,
                TaskStatus.RUNNING.name(),
                targetStatus.name(),
                expectedVersion,
                null,
                decisionSource == null ? null : decisionSource.name(),
                riskScore,
                truncateReason(reason),
                existing.getRetryCount()
        );
        if (rows == 0) {
            log.warn("CAS transition rejected for taskId={} RUNNING->{} expectedVersion={}",
                    taskId, targetStatus, expectedVersion);
            return false;
        }

        ReviewTask updated = reviewTaskMapper.findByTaskId(taskId);
        if (targetStatus.isTerminal() && updated.getCallbackUrl() != null && !updated.getCallbackUrl().isBlank()) {
            recordCallbackOutbox(updated);
        }
        publishStatusEvent(updated, "TASK_STATUS_CHANGED");
        return true;
    }

    /**
     * Transitions a RUNNING task back to PENDING (for retry backoff or zombie lease recovery).
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean requeueRunningToPending(String taskId,
                                           Integer expectedVersion,
                                           int newRetryCount,
                                           String reason,
                                           boolean emitDispatchOutbox) {
        validateTransition(TaskStatus.RUNNING, TaskStatus.PENDING);
        int rows = reviewTaskMapper.casTransition(
                taskId,
                TaskStatus.RUNNING.name(),
                TaskStatus.PENDING.name(),
                expectedVersion,
                null,
                null,
                null,
                truncateReason(reason),
                newRetryCount
        );
        if (rows == 0) {
            return false;
        }
        ReviewTask updated = reviewTaskMapper.findByTaskId(taskId);
        if (emitDispatchOutbox) {
            Map<String, Object> dispatchPayload = new LinkedHashMap<>();
            dispatchPayload.put("taskId", updated.getTaskId());
            dispatchPayload.put("bizType", updated.getBizType());
            dispatchPayload.put("bizId", updated.getBizId());
            dispatchPayload.put("queue", "SLOW_RETRY");
            dispatchPayload.put("traceId", TraceContext.getOrCreate());
            outboxService.recordEventAndScheduleDispatch(OutboxEventType.TASK_DISPATCH, updated.getTaskId(), dispatchPayload);
        }
        publishStatusEvent(updated, "TASK_STATUS_CHANGED");
        return true;
    }

    /**
     * Manual reviewer fallback decision with strict optimistic locking.
     */
    @Transactional(rollbackFor = Exception.class)
    public ReviewTask applyManualDecision(String taskId,
                                          Integer expectedVersion,
                                          TaskStatus targetStatus,
                                          String reason,
                                          String reviewer) {
        ReviewTask existing = reviewTaskMapper.findByTaskId(taskId);
        if (existing == null) {
            throw new TaskNotFoundException(taskId);
        }
        TaskStatus currentStatus = TaskStatus.valueOf(existing.getStatus());
        if (currentStatus != TaskStatus.MANUAL_REVIEW) {
            throw new IllegalStateTransitionException(
                    "Task " + taskId + " is in state " + currentStatus + ", expected MANUAL_REVIEW");
        }
        validateTransition(TaskStatus.MANUAL_REVIEW, targetStatus);

        Integer versionToUse = expectedVersion != null ? expectedVersion : existing.getVersion();
        String finalReason = (reviewer != null && !reviewer.isBlank())
                ? "[Manual:" + reviewer + "] " + (reason == null ? "" : reason)
                : "[Manual] " + (reason == null ? "" : reason);

        int rows = reviewTaskMapper.casTransition(
                taskId,
                TaskStatus.MANUAL_REVIEW.name(),
                targetStatus.name(),
                versionToUse,
                null,
                DecisionSource.MANUAL.name(),
                existing.getRiskScore(),
                truncateReason(finalReason),
                existing.getRetryCount()
        );
        if (rows == 0) {
            throw new OptimisticLockConflictException(
                    "Concurrent update detected for taskId=" + taskId + ", expectedVersion=" + versionToUse);
        }

        ReviewTask updated = reviewTaskMapper.findByTaskId(taskId);
        if (updated.getCallbackUrl() != null && !updated.getCallbackUrl().isBlank()) {
            recordCallbackOutbox(updated);
        }
        publishStatusEvent(updated, "MANUAL_DECISION");
        return updated;
    }

    /**
     * Force-transition from PENDING/RUNNING to MANUAL_REVIEW or FAILED when entering DLQ.
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean markDlqFallback(String taskId, TaskStatus targetStatus, String reason) {
        ReviewTask existing = reviewTaskMapper.findByTaskId(taskId);
        if (existing == null) {
            return false;
        }
        TaskStatus current = TaskStatus.valueOf(existing.getStatus());
        if (current.isTerminal() || current == TaskStatus.MANUAL_REVIEW) {
            return false;
        }
        // If PENDING, first claim or move directly only from valid states
        if (current == TaskStatus.PENDING) {
            int claimed = reviewTaskMapper.casTransition(
                    taskId, TaskStatus.PENDING.name(), TaskStatus.RUNNING.name(),
                    existing.getVersion(), LocalDateTime.now().plusSeconds(30),
                    null, null, null, existing.getRetryCount());
            if (claimed == 0) {
                return false;
            }
            existing = reviewTaskMapper.findByTaskId(taskId);
        }
        return completeFromRunning(
                taskId,
                existing.getVersion(),
                targetStatus,
                DecisionSource.RULE,
                existing.getRiskScore(),
                reason
        );
    }

    private void recordCallbackOutbox(ReviewTask task) {
        Map<String, Object> cbPayload = new LinkedHashMap<>();
        cbPayload.put("taskId", task.getTaskId());
        cbPayload.put("bizType", task.getBizType());
        cbPayload.put("bizId", task.getBizId());
        cbPayload.put("status", task.getStatus());
        cbPayload.put("decisionSource", task.getDecisionSource());
        cbPayload.put("riskScore", task.getRiskScore());
        cbPayload.put("reason", task.getReason());
        cbPayload.put("callbackUrl", task.getCallbackUrl());
        cbPayload.put("version", task.getVersion());
        cbPayload.put("traceId", TraceContext.getOrCreate());
        outboxService.recordEventAndScheduleDispatch(OutboxEventType.RESULT_CALLBACK, task.getTaskId(), cbPayload);
    }

    private void publishStatusEvent(ReviewTask task, String eventType) {
        TaskEventPublisher publisher = eventPublisherProvider.getIfAvailable();
        if (publisher == null) {
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("version", task.getVersion());
        data.put("riskScore", task.getRiskScore());
        data.put("retryCount", task.getRetryCount());
        publisher.publish(TaskSseEvent.builder()
                .taskId(task.getTaskId())
                .eventType(eventType)
                .taskStatus(task.getStatus())
                .decisionSource(task.getDecisionSource())
                .reason(task.getReason())
                .data(data)
                .traceId(TraceContext.get())
                .build());
    }

    private void validateTransition(TaskStatus from, TaskStatus to) {
        if (!canTransition(from, to)) {
            throw new IllegalStateTransitionException("Illegal FSM transition: " + from + " -> " + to);
        }
    }

    private String truncateReason(String reason) {
        if (reason == null) {
            return null;
        }
        return reason.length() > 500 ? reason.substring(0, 500) : reason;
    }
}
