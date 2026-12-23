# OpsPilot 系统架构设计

**OpsPilot** 是面向微服务故障排查与应急处置（On-Call Copilot）的企业级 **Agent 持久化编排与 MCP 工具治理平台**。项目基于 **Java 21 + Spring Boot 3.5 + Spring AI 1.1 + Spring AI Alibaba** 构建，目标是把不稳定的大模型封装成高可用、可控、可观测、可评测的生产级分布式后端系统。

---

## 一、 模块划分（6 模块 Maven 工程）

| 模块 | 核心职责 |
| :--- | :--- |
| `opspilot-common` | 共享领域模型：`AgentEvent` SSE 协议、`GraphState`、`CheckpointRecord`、`ToolDescriptor`、`ToolRiskLevel`、`TraceSpan`、`IncidentScenario` |
| `opspilot-mcp-server` | 企业运维 MCP Server（后续扩容至 50+ 只读诊断/高危写操作/干扰工具）+ 确定性微服务故障仿真库 |
| `opspilot-sandbox` | 安全脚本执行沙箱：抽象 `SandboxExecutor`，默认提供 `LocalMockSandboxExecutor`，`docker` 模式接入 `docker-java` 预热容器池 |
| `opspilot-core` | 核心运行时：Durable StateGraph 编排内核、PostgreSQL Checkpoint & HITL 暂停恢复、MCP 网关与 Hybrid Tool RAG 路由、Redis 分布式锁与幂等护栏、JDK 21 虚拟线程 SSE + Redis Stream `Last-Event-ID` 补发、分层记忆与 Context 压缩、OTel Trace 埋点 |
| `opspilot-eval` | 录制回放（Record & Replay）与自动化 Benchmark 评测套件（根因准确率、工具精确率/召回率、Token 节省率、安全拦截率） |
| `opspilot-app` | Spring Boot 3 可运行入口、REST/SSE/Approval/Eval API 以及内嵌交互式 Web 控制台（`static/index.html`） |

---

## 二、 整体架构图

```mermaid
flowchart TB
    User["值班工程师 / Web Console"] -->|HTTP / SSE Last-Event-ID| API["opspilot-app (Spring Boot 3 + Virtual Threads)"]
    API --> Orch["AgentOrchestrator / Durable StateGraph"]
    API --> SSE["SseEventHub (Memory Ring / Redis Stream)"]

    subgraph Core["opspilot-core"]
        Orch --> Router["Hybrid Tool RAG Router (BM25 + Vector)"]
        Orch --> Guard["Write Guardrail (Redis Lock + Idempotency + HITL)"]
        Orch --> Mem["Layered Memory & Context Compressor"]
        Orch --> LLM["LlmClient (Simulated / Spring AI OpenAI-Compat)"]
        Orch --> Trace["OTel Trace & Cost Attribution"]
    end

    Router --> MCP["opspilot-mcp-server (50+ Ops Tools & Incident Sim)"]
    Guard --> PG[("PostgreSQL + pgvector")]
    Orch -->|Checkpoint / Resume| PG
    Mem --> PG
    Guard --> Redis[("Redis (Lock / Idempotency / RateLimit / Stream)")]
    Orch --> Sandbox["opspilot-sandbox (Local Mock / docker-java Warm Pool)"]
    Trace --> Jaeger["Jaeger (OTLP HTTP/gRPC)"]
    Eval["opspilot-eval (Record & Replay + Benchmark)"] --> Orch
```

---

## 三、 高危写操作审批中断（HITL Checkpoint）时序

```mermaid
sequenceDiagram
    participant U as 值班工程师
    participant A as OpsPilot API / SSE
    participant G as StateGraph Orchestrator
    participant L as LLM Client
    participant DB as PostgreSQL
    participant R as Redis
    participant T as MCP Ops Tool

    U->>A: POST /api/runs (INC-001 告警)
    A->>G: 虚拟线程异步启动诊断
    G-->>U: SSE RUN_STARTED / TOOL_ROUTED
    G->>T: 只读诊断 (metrics / logs / deployments / slow_sql)
    T-->>G: 返回故障证据
    G->>L: 综合推理下一步动作
    L-->>G: 提议 rollback_release (HIGH_RISK_WRITE)
    G->>DB: 保存 GraphCheckpoint + ApprovalRequest (PENDING)
    G-->>U: SSE APPROVAL_REQUIRED (挂起等待)
    U->>A: POST /api/approvals/{id}/decision (APPROVE)
    A->>R: 获取分布式锁 + 校验幂等键
    A->>DB: 加载 Checkpoint 恢复 GraphState
    G->>T: 执行 rollback_release (带 idempotencyKey)
    T-->>G: 回滚成功
    G->>T: 自动复查指标确认恢复
    G-->>U: SSE FINAL_ANSWER / RUN_COMPLETED
```

---

## 四、 关键生产级设计

1. **高并发慢 I/O 优化**：全局开启 JDK 21 Virtual Threads（`spring.threads.virtual.enabled=true`），SSE 长连接与工具调用不再受限于传统线程池。
2. **断点续传与防重**：
   - 执行链路每步产生 `CheckpointRecord`，服务重启或人工审批后精确恢复。
   - SSE 事件采用单调递增 `eventId`，支持浏览器重连携带 `Last-Event-ID` 无缝补发丢失事件（M1 为内存环形缓冲，M3 升级 Redis Stream）。
   - 写操作工具强制经过 **Redis 分布式锁 + 业务幂等键 + 参数 Schema 校验**。
3. **上下文与工具治理**：
   - 通过 Tool RAG 从 50+ 工具中动态召回 Top-K，大幅压缩 System Prompt Token 并提升工具选择准确率。
   - 长日志自动摘要压缩，避免上下文溢出（Context Overflow）与注意力分散。
   - 历史故障复盘写入 `pgvector` HNSW 索引，支持新旧事实冲突更新与失效标记。
4. **双模式零门槛运行**：
   - 默认 `local` 模式：H2 内存库 + 确定性 `SimulatedLlmClient` + `LocalMockSandboxExecutor`，**无需启动 Docker 和 API Key** 即可完整跑通、演示和执行测试。
   - `docker` 模式：通过 `docker-compose.yml` 一键拉起 `pgvector`、`Redis`、`Jaeger`，并支持切换 `OPSPILOT_LLM_MODE=openai` 对接 DeepSeek / Qwen / OpenAI 等任意兼容接口。
