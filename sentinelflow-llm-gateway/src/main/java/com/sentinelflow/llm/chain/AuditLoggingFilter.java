package com.sentinelflow.llm.chain;

import com.sentinelflow.domain.entity.LlmAuditLog;
import com.sentinelflow.domain.mapper.LlmAuditLogMapper;
import com.sentinelflow.llm.model.LlmGatewayResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Filter 4: Persists token accounting, latency, schema validity, attempt count, and raw output
 * to llm_audit_log for cost governance and offline prompt evaluation.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditLoggingFilter implements LlmFilter {

    private final LlmAuditLogMapper llmAuditLogMapper;

    @Override
    public int order() {
        return 35;
    }

    @Override
    public LlmGatewayResult doFilter(LlmFilterContext context, LlmFilterChain chain) {
        try {
            return chain.next(context);
        } finally {
            for (LlmAuditLog entry : context.getAuditLogs()) {
                try {
                    llmAuditLogMapper.insert(entry);
                } catch (Exception ex) {
                    log.warn("Failed to persist llm_audit_log for taskId={}: {}",
                            entry.getTaskId(), ex.getMessage());
                }
            }
        }
    }
}
