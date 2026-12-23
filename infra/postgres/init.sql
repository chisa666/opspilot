-- OpsPilot PostgreSQL + pgvector Schema
-- Covers durable StateGraph checkpoints, HITL approvals, layered long-term memory, OTel traces, and eval runs.

CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS agent_runs (
    run_id          VARCHAR(64) PRIMARY KEY,
    incident_id     VARCHAR(64),
    alert_message   TEXT NOT NULL,
    status          VARCHAR(32) NOT NULL,
    step_count      INT NOT NULL DEFAULT 0,
    total_tokens    INT NOT NULL DEFAULT 0,
    final_report    TEXT,
    error_message   TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS graph_checkpoints (
    checkpoint_id   VARCHAR(64) PRIMARY KEY,
    run_id          VARCHAR(64) NOT NULL REFERENCES agent_runs(run_id) ON DELETE CASCADE,
    step_number     INT NOT NULL,
    node_name       VARCHAR(128) NOT NULL,
    state_json      JSONB NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_checkpoints_run_step
    ON graph_checkpoints(run_id, step_number DESC);

CREATE TABLE IF NOT EXISTS approval_requests (
    approval_id     VARCHAR(64) PRIMARY KEY,
    run_id          VARCHAR(64) NOT NULL REFERENCES agent_runs(run_id) ON DELETE CASCADE,
    checkpoint_id   VARCHAR(64) REFERENCES graph_checkpoints(checkpoint_id) ON DELETE SET NULL,
    tool_name       VARCHAR(128) NOT NULL,
    arguments_json  JSONB NOT NULL,
    risk_level      VARCHAR(32) NOT NULL,
    reason          TEXT,
    idempotency_key VARCHAR(128) NOT NULL UNIQUE,
    status          VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    reviewer        VARCHAR(128),
    review_comment  TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    resolved_at     TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_approvals_run_status
    ON approval_requests(run_id, status);

CREATE TABLE IF NOT EXISTS incident_memories (
    memory_id       VARCHAR(64) PRIMARY KEY,
    service_name    VARCHAR(128) NOT NULL,
    memory_type     VARCHAR(32) NOT NULL, -- EPISODIC | SEMANTIC | POSTMORTEM
    title           VARCHAR(255) NOT NULL,
    content         TEXT NOT NULL,
    metadata_json   JSONB,
    embedding       vector(1536),
    superseded_by   VARCHAR(64),
    is_active       BOOLEAN NOT NULL DEFAULT TRUE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_incident_memories_service
    ON incident_memories(service_name, is_active);

CREATE INDEX IF NOT EXISTS idx_incident_memories_embedding_hnsw
    ON incident_memories USING hnsw (embedding vector_cosine_ops);

CREATE TABLE IF NOT EXISTS agent_traces (
    trace_id        VARCHAR(64) PRIMARY KEY,
    run_id          VARCHAR(64) NOT NULL REFERENCES agent_runs(run_id) ON DELETE CASCADE,
    total_latency_ms BIGINT NOT NULL DEFAULT 0,
    ttft_ms         BIGINT NOT NULL DEFAULT 0,
    prompt_tokens   INT NOT NULL DEFAULT 0,
    completion_tokens INT NOT NULL DEFAULT 0,
    estimated_cost_usd NUMERIC(10, 6) NOT NULL DEFAULT 0,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS agent_spans (
    span_id         VARCHAR(64) PRIMARY KEY,
    trace_id        VARCHAR(64) NOT NULL REFERENCES agent_traces(trace_id) ON DELETE CASCADE,
    parent_span_id  VARCHAR(64),
    span_type       VARCHAR(32) NOT NULL, -- PLAN | LLM | TOOL | MEMORY | GUARDRAIL | SANDBOX
    name            VARCHAR(128) NOT NULL,
    status          VARCHAR(32) NOT NULL,
    latency_ms      BIGINT NOT NULL DEFAULT 0,
    prompt_tokens   INT NOT NULL DEFAULT 0,
    completion_tokens INT NOT NULL DEFAULT 0,
    input_json      JSONB,
    output_json     JSONB,
    error_message   TEXT,
    started_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_agent_spans_trace
    ON agent_spans(trace_id, started_at ASC);

CREATE TABLE IF NOT EXISTS eval_runs (
    eval_id         VARCHAR(64) PRIMARY KEY,
    suite_name      VARCHAR(128) NOT NULL,
    mode_tag        VARCHAR(64) NOT NULL, -- e.g. full-tools | tool-rag | with-memory
    total_cases     INT NOT NULL,
    passed_cases    INT NOT NULL,
    tool_precision  DOUBLE PRECISION,
    tool_recall     DOUBLE PRECISION,
    avg_tokens      DOUBLE PRECISION,
    avg_latency_ms  DOUBLE PRECISION,
    summary_json    JSONB NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
