package com.sentinelflow.domain.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TaskSseEvent {
    private String taskId;
    /**
     * TASK_STATUS_CHANGED | NODE_COMPLETED | MANUAL_DECISION
     */
    private String eventType;
    private String taskStatus;
    private String nodeId;
    private String nodeStatus;
    private Integer costMs;
    private String decisionSource;
    private String reason;
    private Map<String, Object> data;
    private String traceId;
    @Builder.Default
    private Instant timestamp = Instant.now();
}
