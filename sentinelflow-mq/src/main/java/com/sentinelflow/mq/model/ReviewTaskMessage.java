package com.sentinelflow.mq.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ReviewTaskMessage {
    private String taskId;
    private String bizType;
    private String bizId;
    /**
     * FAST | SLOW_RETRY
     */
    private String queue;
    private String traceId;
    private int retryAttempt;
    private String lastError;
}
