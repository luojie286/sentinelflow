package com.sentinelflow.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("review_task")
public class ReviewTask {
    @TableId(type = IdType.AUTO)
    private Long id;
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
    private LocalDateTime leaseExpireTime;
    private Integer retryCount;
    private Integer version;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
