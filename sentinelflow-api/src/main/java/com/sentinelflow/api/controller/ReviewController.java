package com.sentinelflow.api.controller;

import com.sentinelflow.api.dto.ManualDecisionRequest;
import com.sentinelflow.api.dto.ReviewTaskDetailResponse;
import com.sentinelflow.api.dto.SubmitReviewRequest;
import com.sentinelflow.api.sse.SseTaskEventBus;
import com.sentinelflow.domain.entity.LlmAuditLog;
import com.sentinelflow.domain.entity.NodeExecutionLog;
import com.sentinelflow.domain.entity.ReviewTask;
import com.sentinelflow.domain.enums.TaskStatus;
import com.sentinelflow.domain.exception.TaskNotFoundException;
import com.sentinelflow.domain.mapper.LlmAuditLogMapper;
import com.sentinelflow.domain.mapper.ReviewTaskMapper;
import com.sentinelflow.domain.model.ReviewPayload;
import com.sentinelflow.domain.model.SubmitReviewResult;
import com.sentinelflow.domain.service.NodeSnapshotService;
import com.sentinelflow.domain.service.ReviewIngestionService;
import com.sentinelflow.domain.service.TaskStateMachineService;
import com.sentinelflow.domain.util.TraceContext;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal 3-endpoint contract (Section IV):
 * 1. POST /api/v1/reviews                          - Idempotent async task ingestion (<20ms)
 * 2. GET  /api/v1/reviews/{taskId} (+ /events SSE) - Task state & DAG node execution trace
 * 3. POST /api/v1/reviews/{taskId}/manual-decision - Optimistic-locked manual fallback review
 */
@RestController
@RequestMapping("/api/v1/reviews")
@RequiredArgsConstructor
public class ReviewController {

    private final ReviewIngestionService ingestionService;
    private final TaskStateMachineService stateMachineService;
    private final ReviewTaskMapper reviewTaskMapper;
    private final NodeSnapshotService nodeSnapshotService;
    private final LlmAuditLogMapper llmAuditLogMapper;
    private final SseTaskEventBus sseTaskEventBus;

    /**
     * 1. Submit review task (idempotent local TX + Outbox, zero AI blocking).
     */
    @PostMapping
    public ResponseEntity<Map<String, Object>> submitReview(@Valid @RequestBody SubmitReviewRequest request) {
        long start = System.currentTimeMillis();
        ReviewPayload payload = ReviewPayload.builder()
                .bizType(request.getBizType())
                .bizId(request.getBizId())
                .content(request.getContent())
                .category(request.getCategory())
                .merchantId(request.getMerchantId())
                .riskLevel(request.getRiskLevel())
                .callbackUrl(request.getCallbackUrl())
                .faultFlags(request.getFaultFlags())
                .build();

        SubmitReviewResult result = ingestionService.submitReview(payload);
        ReviewTask task = result.getTask();
        long costMs = System.currentTimeMillis() - start;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("taskId", task.getTaskId());
        body.put("bizType", task.getBizType());
        body.put("bizId", task.getBizId());
        body.put("status", task.getStatus());
        body.put("version", task.getVersion());
        body.put("idempotentHit", result.isIdempotentHit());
        body.put("traceId", TraceContext.get());
        body.put("ingestCostMs", costMs);

        HttpStatus httpStatus = result.isIdempotentHit() ? HttpStatus.OK : HttpStatus.ACCEPTED;
        return ResponseEntity.status(httpStatus).body(body);
    }

    /**
     * 2. Query task state, final decision, DAG node snapshots, and LLM audit ledger.
     */
    @GetMapping("/{taskId}")
    public ReviewTaskDetailResponse getReviewTask(@PathVariable("taskId") String taskId) {
        ReviewTask task = reviewTaskMapper.findByTaskId(taskId);
        if (task == null) {
            throw new TaskNotFoundException(taskId);
        }
        List<NodeExecutionLog> nodes = nodeSnapshotService.findAllByTaskId(taskId);
        List<LlmAuditLog> audits = llmAuditLogMapper.findByTaskId(taskId);
        return ReviewTaskDetailResponse.from(task, nodes, audits);
    }

    /**
     * 2b. Real-time SSE stream for DAG execution timeline on the single-page workbench.
     */
    @GetMapping(value = "/{taskId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamTaskEvents(@PathVariable("taskId") String taskId) {
        ReviewTask task = reviewTaskMapper.findByTaskId(taskId);
        if (task == null) {
            throw new TaskNotFoundException(taskId);
        }
        return sseTaskEventBus.subscribe(taskId);
    }

    /**
     * 3. Manual fallback reviewer decision with optimistic locking.
     */
    @PostMapping("/{taskId}/manual-decision")
    public ReviewTaskDetailResponse submitManualDecision(@PathVariable("taskId") String taskId,
                                                         @Valid @RequestBody ManualDecisionRequest request) {
        ReviewTask updated = stateMachineService.applyManualDecision(
                taskId,
                request.getVersion(),
                TaskStatus.valueOf(request.getDecision()),
                request.getReason(),
                request.getReviewer()
        );
        return ReviewTaskDetailResponse.from(
                updated,
                nodeSnapshotService.findAllByTaskId(taskId),
                llmAuditLogMapper.findByTaskId(taskId)
        );
    }

    /**
     * Minimal queue reader for the single-page workbench (e.g., ?status=MANUAL_REVIEW&limit=30).
     */
    @GetMapping
    public List<ReviewTask> listTasks(@RequestParam(name = "status", required = false) String status,
                                      @RequestParam(name = "limit", defaultValue = "30") int limit) {
        int safeLimit = Math.min(Math.max(1, limit), 100);
        if (status != null && !status.isBlank()) {
            return reviewTaskMapper.findByStatusOrderByUpdatedAtDesc(status.trim().toUpperCase(), safeLimit);
        }
        return reviewTaskMapper.findRecentTasks(safeLimit);
    }
}
