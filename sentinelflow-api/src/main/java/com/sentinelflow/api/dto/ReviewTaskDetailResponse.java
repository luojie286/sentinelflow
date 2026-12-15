package com.sentinelflow.api.dto;

import com.sentinelflow.domain.entity.LlmAuditLog;
import com.sentinelflow.domain.entity.NodeExecutionLog;
import com.sentinelflow.domain.entity.ReviewTask;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@Data
@Builder
public class ReviewTaskDetailResponse {
    private String taskId;
    private String bizType;
    private String bizId;
    private String contentHash;
    private String payloadJson;
    private String status;
    private String decisionSource;
    private BigDecimal riskScore;
    private String reason;
    private String callbackUrl;
    private Integer retryCount;
    private Integer version;
    private LocalDateTime leaseExpireTime;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private List<NodeExecutionLog> nodes;
    private List<LlmAuditLog> llmAudits;

    public static ReviewTaskDetailResponse from(ReviewTask task,
                                                List<NodeExecutionLog> nodes,
                                                List<LlmAuditLog> llmAudits) {
        return ReviewTaskDetailResponse.builder()
                .taskId(task.getTaskId())
                .bizType(task.getBizType())
                .bizId(task.getBizId())
                .contentHash(task.getContentHash())
                .payloadJson(task.getPayloadJson())
                .status(task.getStatus())
                .decisionSource(task.getDecisionSource())
                .riskScore(task.getRiskScore())
                .reason(task.getReason())
                .callbackUrl(task.getCallbackUrl())
                .retryCount(task.getRetryCount())
                .version(task.getVersion())
                .leaseExpireTime(task.getLeaseExpireTime())
                .createdAt(task.getCreatedAt())
                .updatedAt(task.getUpdatedAt())
                .nodes(nodes)
                .llmAudits(llmAudits)
                .build();
    }
}
