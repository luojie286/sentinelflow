CREATE TABLE IF NOT EXISTS review_task (
    id                BIGINT PRIMARY KEY AUTO_INCREMENT,
    task_id           VARCHAR(64)  NOT NULL,
    biz_type          VARCHAR(32)  NOT NULL,
    biz_id            VARCHAR(64)  NOT NULL,
    content_hash      VARCHAR(64)  NOT NULL,
    payload_json      TEXT         NOT NULL,
    status            VARCHAR(32)  NOT NULL,
    decision_source   VARCHAR(32),
    risk_score        DECIMAL(5,4),
    reason            VARCHAR(512),
    callback_url      VARCHAR(256),
    lease_expire_time TIMESTAMP,
    retry_count       INT          NOT NULL DEFAULT 0,
    version           INT          NOT NULL DEFAULT 0,
    created_at        TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_task_id UNIQUE (task_id),
    CONSTRAINT uk_biz_idempotent UNIQUE (biz_type, biz_id)
);

CREATE TABLE IF NOT EXISTS node_execution_log (
    id           BIGINT PRIMARY KEY AUTO_INCREMENT,
    task_id      VARCHAR(64) NOT NULL,
    node_id      VARCHAR(64) NOT NULL,
    node_status  VARCHAR(16) NOT NULL,
    input_json   TEXT,
    output_json  TEXT,
    cost_ms      INT         NOT NULL DEFAULT 0,
    error_msg    VARCHAR(512),
    trace_id     VARCHAR(64),
    created_at   TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_task_node UNIQUE (task_id, node_id)
);

CREATE TABLE IF NOT EXISTS outbox_event (
    id              BIGINT PRIMARY KEY AUTO_INCREMENT,
    event_id        VARCHAR(64) NOT NULL,
    event_type      VARCHAR(32) NOT NULL,
    aggregate_id    VARCHAR(64) NOT NULL,
    payload_json    TEXT        NOT NULL,
    status          VARCHAR(16) NOT NULL DEFAULT 'NEW',
    retry_count     INT         NOT NULL DEFAULT 0,
    next_retry_time TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at      TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_event_id UNIQUE (event_id)
);

CREATE TABLE IF NOT EXISTS llm_audit_log (
    id                BIGINT PRIMARY KEY AUTO_INCREMENT,
    task_id           VARCHAR(64) NOT NULL,
    provider          VARCHAR(32) NOT NULL,
    model_name        VARCHAR(64) NOT NULL,
    prompt_version    VARCHAR(32) NOT NULL,
    prompt_tokens     INT         NOT NULL DEFAULT 0,
    completion_tokens INT         NOT NULL DEFAULT 0,
    latency_ms        INT         NOT NULL DEFAULT 0,
    schema_valid      INT         NOT NULL,
    attempt_no        INT         NOT NULL DEFAULT 1,
    degraded          INT         NOT NULL DEFAULT 0,
    raw_response      TEXT,
    created_at        TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP
);
