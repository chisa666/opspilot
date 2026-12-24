-- H2 (MODE=PostgreSQL) compatible schema for local/test zero-Docker profile.

CREATE TABLE IF NOT EXISTS agent_runs (
    run_id          VARCHAR(64) PRIMARY KEY,
    incident_id     VARCHAR(64),
    alert_message   CLOB NOT NULL,
    status          VARCHAR(32) NOT NULL,
    step_count      INT NOT NULL DEFAULT 0,
    total_tokens    INT NOT NULL DEFAULT 0,
    final_report    CLOB,
    error_message   CLOB,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS graph_checkpoints (
    checkpoint_id   VARCHAR(64) PRIMARY KEY,
    run_id          VARCHAR(64) NOT NULL REFERENCES agent_runs(run_id) ON DELETE CASCADE,
    version         INT NOT NULL DEFAULT 0,
    step_number     INT NOT NULL,
    node_name       VARCHAR(128) NOT NULL,
    state_json      CLOB NOT NULL,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_checkpoints_run_version UNIQUE (run_id, version)
);

CREATE INDEX IF NOT EXISTS idx_checkpoints_run_step
    ON graph_checkpoints(run_id, step_number DESC);

CREATE INDEX IF NOT EXISTS idx_checkpoints_run_version
    ON graph_checkpoints(run_id, version DESC);

CREATE TABLE IF NOT EXISTS approval_requests (
    approval_id     VARCHAR(64) PRIMARY KEY,
    run_id          VARCHAR(64) NOT NULL REFERENCES agent_runs(run_id) ON DELETE CASCADE,
    checkpoint_id   VARCHAR(64) REFERENCES graph_checkpoints(checkpoint_id) ON DELETE SET NULL,
    tool_name       VARCHAR(128) NOT NULL,
    arguments_json  CLOB NOT NULL,
    risk_level      VARCHAR(32) NOT NULL,
    reason          CLOB,
    idempotency_key VARCHAR(128) NOT NULL UNIQUE,
    status          VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    reviewer        VARCHAR(128),
    review_comment  CLOB,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    resolved_at     TIMESTAMP WITH TIME ZONE
);

CREATE INDEX IF NOT EXISTS idx_approvals_run_status
    ON approval_requests(run_id, status);

CREATE TABLE IF NOT EXISTS agent_outbox_tasks (
    task_id         VARCHAR(64) PRIMARY KEY,
    task_type       VARCHAR(64) NOT NULL,
    run_id          VARCHAR(64) NOT NULL REFERENCES agent_runs(run_id) ON DELETE CASCADE,
    approval_id     VARCHAR(64) NOT NULL UNIQUE,
    payload_json    CLOB NOT NULL,
    status          VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    worker_id       VARCHAR(128),
    lease_until     TIMESTAMP WITH TIME ZONE,
    retry_count     INT NOT NULL DEFAULT 0,
    max_retries     INT NOT NULL DEFAULT 3,
    last_error      CLOB,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_outbox_status_lease
    ON agent_outbox_tasks(status, lease_until, created_at);

CREATE TABLE IF NOT EXISTS tool_execution_records (
    execution_id    VARCHAR(64) PRIMARY KEY,
    run_id          VARCHAR(64) NOT NULL REFERENCES agent_runs(run_id) ON DELETE CASCADE,
    approval_id     VARCHAR(64),
    action_id       VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL UNIQUE,
    tool_name       VARCHAR(128) NOT NULL,
    arguments_json  CLOB NOT NULL,
    status          VARCHAR(32) NOT NULL,
    retry_count     INT NOT NULL DEFAULT 0,
    result_json     CLOB,
    error_message   CLOB,
    reconcile_note  CLOB,
    started_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finished_at     TIMESTAMP WITH TIME ZONE,
    updated_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_tool_exec_action_status
    ON tool_execution_records(action_id, status, updated_at DESC);

CREATE INDEX IF NOT EXISTS idx_tool_exec_run
    ON tool_execution_records(run_id, started_at DESC);

CREATE TABLE IF NOT EXISTS agent_traces (
    trace_id          VARCHAR(64) PRIMARY KEY,
    run_id            VARCHAR(64) NOT NULL REFERENCES agent_runs(run_id) ON DELETE CASCADE,
    total_latency_ms  BIGINT NOT NULL DEFAULT 0,
    ttft_ms           BIGINT NOT NULL DEFAULT 0,
    prompt_tokens     INT NOT NULL DEFAULT 0,
    completion_tokens INT NOT NULL DEFAULT 0,
    estimated_cost_usd DECIMAL(10, 6) NOT NULL DEFAULT 0,
    created_at        TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS agent_spans (
    span_id           VARCHAR(64) PRIMARY KEY,
    trace_id          VARCHAR(64) NOT NULL REFERENCES agent_traces(trace_id) ON DELETE CASCADE,
    parent_span_id    VARCHAR(64),
    span_type         VARCHAR(32) NOT NULL,
    name              VARCHAR(128) NOT NULL,
    status            VARCHAR(32) NOT NULL,
    latency_ms        BIGINT NOT NULL DEFAULT 0,
    prompt_tokens     INT NOT NULL DEFAULT 0,
    completion_tokens INT NOT NULL DEFAULT 0,
    input_json        CLOB,
    output_json       CLOB,
    error_message     CLOB,
    started_at        TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS incident_memories (
    memory_id       VARCHAR(64) PRIMARY KEY,
    service_name    VARCHAR(128) NOT NULL,
    memory_type     VARCHAR(32) NOT NULL,
    title           VARCHAR(255) NOT NULL,
    content         CLOB NOT NULL,
    metadata_json   CLOB,
    embedding_json  CLOB,
    superseded_by   VARCHAR(64),
    is_active       BOOLEAN NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_incident_memories_service
    ON incident_memories(service_name, is_active);

CREATE TABLE IF NOT EXISTS eval_runs (
    eval_id         VARCHAR(64) PRIMARY KEY,
    suite_name      VARCHAR(128) NOT NULL,
    mode_tag        VARCHAR(64) NOT NULL,
    total_cases     INT NOT NULL,
    passed_cases    INT NOT NULL,
    tool_precision  DOUBLE PRECISION,
    tool_recall     DOUBLE PRECISION,
    avg_tokens      DOUBLE PRECISION,
    avg_latency_ms  DOUBLE PRECISION,
    summary_json    CLOB NOT NULL,
    created_at      TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
