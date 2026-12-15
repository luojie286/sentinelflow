package com.sentinelflow.llm.chain;

import com.sentinelflow.domain.entity.LlmAuditLog;
import com.sentinelflow.llm.model.LlmReviewRequest;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

@Data
public class LlmFilterContext {
    private final LlmReviewRequest request;
    private String maskedContent;
    private int estimatedTokens;
    private final List<LlmAuditLog> auditLogs = new ArrayList<>();

    public LlmFilterContext(LlmReviewRequest request) {
        this.request = request;
        this.maskedContent = request.getContent();
    }

    public void addAuditLog(LlmAuditLog logEntry) {
        this.auditLogs.add(logEntry);
    }
}
