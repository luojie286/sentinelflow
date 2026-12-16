package com.sentinelflow.domain.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sentinelflow.domain.entity.ReviewTask;
import com.sentinelflow.domain.enums.OutboxEventType;
import com.sentinelflow.domain.enums.TaskStatus;
import com.sentinelflow.domain.mapper.ReviewTaskMapper;
import com.sentinelflow.domain.model.ReviewPayload;
import com.sentinelflow.domain.model.SubmitReviewResult;
import com.sentinelflow.domain.util.ContentHashUtil;
import com.sentinelflow.domain.util.TraceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewIngestionService {

    private final ReviewTaskMapper reviewTaskMapper;
    private final OutboxService outboxService;
    private final ObjectMapper objectMapper;

    /**
     * Synchronous ingestion path (<20ms):
     * 1. Idempotent lookup by (biz_type, biz_id).
     * 2. Atomic local TX inserting review_task + outbox_event(TASK_DISPATCH).
     * 3. Zero external HTTP/LLM/MQ blocking inside the transaction.
     * <p>
     * READ_COMMITTED is required: the duplicate-key race recovery below must observe the
     * winner's committed row. Under REPEATABLE READ the transaction snapshot is established
     * at the first lookup (before the winner commits), so the post-collision lookup would
     * miss the winner and wrongly leak DuplicateKeyException to concurrent submitters.
     */
    @Transactional(rollbackFor = Exception.class, isolation = Isolation.READ_COMMITTED)
    public SubmitReviewResult submitReview(ReviewPayload payload) {
        ReviewTask existing = reviewTaskMapper.findByBizKey(payload.getBizType(), payload.getBizId());
        if (existing != null) {
            log.info("Idempotent hit on ingestion: bizType={}, bizId={}, taskId={}",
                    payload.getBizType(), payload.getBizId(), existing.getTaskId());
            return SubmitReviewResult.builder()
                    .task(existing)
                    .idempotentHit(true)
                    .build();
        }

        String taskId = "tsk_" + UUID.randomUUID().toString().replace("-", "");
        String contentHash = ContentHashUtil.sha256(payload.getCategory(), payload.getContent());
        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Failed to serialize review payload", e);
        }

        ReviewTask task = ReviewTask.builder()
                .taskId(taskId)
                .bizType(payload.getBizType())
                .bizId(payload.getBizId())
                .contentHash(contentHash)
                .payloadJson(payloadJson)
                .status(TaskStatus.PENDING.name())
                .callbackUrl(payload.getCallbackUrl())
                .retryCount(0)
                .version(0)
                .build();

        try {
            reviewTaskMapper.insert(task);
        } catch (DuplicateKeyException ex) {
            ReviewTask raced = reviewTaskMapper.findByBizKey(payload.getBizType(), payload.getBizId());
            if (raced != null) {
                log.info("Idempotent race resolved by uk_biz_idempotent: bizType={}, bizId={}, taskId={}",
                        payload.getBizType(), payload.getBizId(), raced.getTaskId());
                return SubmitReviewResult.builder()
                        .task(raced)
                        .idempotentHit(true)
                        .build();
            }
            throw ex;
        }

        String queue = (payload.getContent() != null && payload.getContent().length() > 500)
                ? "SLOW_RETRY" : "FAST";
        Map<String, Object> dispatchPayload = new LinkedHashMap<>();
        dispatchPayload.put("taskId", taskId);
        dispatchPayload.put("bizType", payload.getBizType());
        dispatchPayload.put("bizId", payload.getBizId());
        dispatchPayload.put("queue", queue);
        dispatchPayload.put("traceId", TraceContext.getOrCreate());

        outboxService.recordEventAndScheduleDispatch(OutboxEventType.TASK_DISPATCH, taskId, dispatchPayload);

        return SubmitReviewResult.builder()
                .task(reviewTaskMapper.findByTaskId(taskId))
                .idempotentHit(false)
                .build();
    }
}
