CREATE DATABASE IF NOT EXISTS sentinelflow
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_unicode_ci;

USE sentinelflow;

-- 5.1 审核任务主表 review_task
CREATE TABLE IF NOT EXISTS review_task (
    id                BIGINT PRIMARY KEY AUTO_INCREMENT,
    task_id           VARCHAR(64)  NOT NULL COMMENT '全局唯一任务ID',
    biz_type          VARCHAR(32)  NOT NULL COMMENT '业务类型: PRODUCT / UGC',
    biz_id            VARCHAR(64)  NOT NULL COMMENT '上游业务单号',
    content_hash      VARCHAR(64)  NOT NULL COMMENT '归一化内容SHA-256指纹(用于缓存与去重)',
    payload_json      JSON         NOT NULL COMMENT '原始待审数据快照',
    status            VARCHAR(32)  NOT NULL COMMENT 'FSM状态: PENDING/RUNNING/MANUAL_REVIEW/APPROVED/REJECTED/FAILED',
    decision_source   VARCHAR(32)           COMMENT '决策来源: RULE/CACHE/LLM/MANUAL',
    risk_score        DECIMAL(5,4)          COMMENT '风险分/置信度',
    reason            VARCHAR(512)          COMMENT '审核结论与命中理由',
    callback_url      VARCHAR(256)          COMMENT '上游Webhook回调地址',
    lease_expire_time DATETIME              COMMENT '执行租约过期时间(防机器宕机产生僵尸任务)',
    retry_count       INT          NOT NULL DEFAULT 0,
    version           INT          NOT NULL DEFAULT 0 COMMENT '乐观锁版本号',
    created_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_task_id (task_id),
    UNIQUE KEY uk_biz_idempotent (biz_type, biz_id),
    KEY idx_status_lease (status, lease_expire_time) COMMENT '用于巡检僵尸任务与人工队列查询'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 5.2 节点执行快照表 node_execution_log (断点续跑 + 审计核心)
CREATE TABLE IF NOT EXISTS node_execution_log (
    id           BIGINT PRIMARY KEY AUTO_INCREMENT,
    task_id      VARCHAR(64) NOT NULL,
    node_id      VARCHAR(64) NOT NULL COMMENT 'LiteFlow节点ID: rulePreFilterNode/merchantCreditNode/categoryRuleNode/cacheCheckNode/llmGatewayNode/arbitrateNode/fastDecisionNode',
    node_status  VARCHAR(16) NOT NULL COMMENT 'SUCCEEDED / FAILED / SKIPPED / DEGRADED',
    input_json   JSON                 COMMENT '节点输入上下文快照',
    output_json  JSON                 COMMENT '节点输出结果快照(断点续跑直接回填)',
    cost_ms      INT         NOT NULL DEFAULT 0,
    error_msg    VARCHAR(512),
    trace_id     VARCHAR(64),
    created_at   DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_task_node (task_id, node_id) COMMENT '单任务单节点幂等快照，重跑直接读取'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 5.3 本地消息表 outbox_event (最终一致性核心)
CREATE TABLE IF NOT EXISTS outbox_event (
    id              BIGINT PRIMARY KEY AUTO_INCREMENT,
    event_id        VARCHAR(64) NOT NULL,
    event_type      VARCHAR(32) NOT NULL COMMENT 'TASK_DISPATCH(投递MQ) / RESULT_CALLBACK(回调上游)',
    aggregate_id    VARCHAR(64) NOT NULL COMMENT '关联task_id',
    payload_json    JSON        NOT NULL,
    status          VARCHAR(16) NOT NULL DEFAULT 'NEW' COMMENT 'NEW / SENT / DEAD',
    retry_count     INT         NOT NULL DEFAULT 0,
    next_retry_time DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at      DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_event_id (event_id),
    KEY idx_scan (status, next_retry_time) COMMENT '定时补偿扫表联合索引'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 5.4 大模型调用审计表 llm_audit_log (成本与效果评测核心)
CREATE TABLE IF NOT EXISTS llm_audit_log (
    id                BIGINT PRIMARY KEY AUTO_INCREMENT,
    task_id           VARCHAR(64) NOT NULL,
    provider          VARCHAR(32) NOT NULL COMMENT '主备模型供应商',
    model_name        VARCHAR(64) NOT NULL,
    prompt_version    VARCHAR(32) NOT NULL COMMENT 'Prompt版本号(用于回放对比)',
    prompt_tokens     INT         NOT NULL DEFAULT 0,
    completion_tokens INT         NOT NULL DEFAULT 0,
    latency_ms        INT         NOT NULL DEFAULT 0,
    schema_valid      TINYINT(1)  NOT NULL COMMENT '是否通过JSON Schema校验',
    attempt_no        INT         NOT NULL DEFAULT 1 COMMENT '第几次尝试(含格式自愈重试)',
    degraded          TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '是否触发降级',
    raw_response      TEXT,
    created_at        DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_task_id (task_id),
    KEY idx_prompt_ver (prompt_version, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
