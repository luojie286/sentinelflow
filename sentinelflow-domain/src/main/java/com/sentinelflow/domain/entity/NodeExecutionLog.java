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
@TableName("node_execution_log")
public class NodeExecutionLog {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String taskId;
    private String nodeId;
    private String nodeStatus;
    private String inputJson;
    private String outputJson;
    private Integer costMs;
    private String errorMsg;
    private String traceId;
    private LocalDateTime createdAt;
}
