package com.sentinelflow.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("llm_audit_log")
public class LlmAuditLog {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String taskId;
    private String provider;
    private String modelName;
    private String promptVersion;
    private Integer promptTokens;
    private Integer completionTokens;
    private Integer latencyMs;
    private Integer schemaValid;
    private Integer attemptNo;
    private Integer degraded;
    private String rawResponse;
    private LocalDateTime createdAt;
}
