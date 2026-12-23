# OpsPilot — 企业级微服务智能故障排查与应急处置 Agent 平台

基于 **Java 21 + Spring Boot 3.5 + Spring AI 1.1 + Spring AI Alibaba** 构建的生产级多模块 Agent 后端系统。将大模型排障与应急处置封装为具备 **52+ MCP 运维工具、Hybrid Tool RAG 动态路由、持久化 StateGraph 编排、HITL 高危人工审批、Redis 分布式锁与幂等护栏、JDK 21 虚拟线程 SSE 断线补发、分层记忆与 Context 压缩、Docker 沙箱预热池、全链路 Trace 与自动化评测** 的高可用工程平台。

## 模块结构

- `opspilot-common` — 共享领域模型、`AgentEvent` SSE 协议、`GraphState`、`ApprovalRequest`、`CheckpointRecord`、`ToolDescriptor`、`IncidentScenario`
- `opspilot-mcp-server` — **52 个企业级运维工具目录** + Spring AI `@Tool` MCP Server 桥接 + 5 个高仿真微服务故障场景
- `opspilot-sandbox` — 安全诊断脚本执行沙箱（默认 `LocalMockSandboxExecutor`，M4 扩展 `docker-java` 预热池）
- `opspilot-core` — Hybrid Tool RAG 路由（BM25 + 向量 + RRF）、写操作参数校验与分布式锁/幂等服务、HITL 审批挂起与恢复、可插拔 `LlmClient`（Mock / OpenAI 兼容）、`SseEventHub`
- `opspilot-eval` — 录制回放与自动化 Eval Benchmark 模型与接口
- `opspilot-app` — Spring Boot 3 应用入口、REST/SSE/Approval/ToolRAG API、内嵌交互式 Web Console（`static/index.html`）

## 快速启动

### 方式一：零依赖本地模式（无需启动容器、无需 API Key）

> 注意：请确保使用 JDK 21 运行 Maven（本机 `JAVA_HOME=D:\JDK 21`）。

```powershell
cd f:\Project\opspilot
mvn clean test
mvn -pl opspilot-app spring-boot:run
```

打开浏览器访问：`http://localhost:8080`，选择故障场景（如 `INC-001`）即可体验 **Hybrid Tool RAG 路由 → 多步排障推理 → 高危写操作 HITL 审批挂起 → 批准/拒绝恢复执行** 的完整闭环。

### 方式二：接入真实大模型（DeepSeek / 通义千问 Qwen / OpenAI 兼容接口）

```powershell
$env:OPSPILOT_LLM_MODE="openai"
$env:OPENAI_BASE_URL="https://api.deepseek.com"
$env:OPENAI_API_KEY="sk-your-key"
$env:OPENAI_MODEL="deepseek-chat"
mvn -pl opspilot-app spring-boot:run
```

### 方式三：复用本机统一中间件容器（零新镜像、零新容器）

本项目**不再创建重复的容器或数据卷**，直接复用本机统一的 `postgres`（`pgvector/pgvector:pg17`，独立 `opspilot` 库）和 `redis`（`redis/redis-stack:7.2.0-v18`，`opspilot:` key 前缀）：

```powershell
docker start postgres redis
# 连接凭证写在本地 .env（已被 .gitignore 忽略）
Get-Content .env | ForEach-Object { if ($_ -match '^([^#=]+)=(.*)$') { [System.Environment]::SetEnvironmentVariable($matches[1], $matches[2]) } }
mvn -pl opspilot-app spring-boot:run "-Dspring-boot.run.profiles=docker"
```

- Web Console：`http://localhost:8080`
- Trace 默认落库 PostgreSQL（`agent_traces` / `agent_spans`），可选通过 `OTEL_EXPORTER_OTLP_ENDPOINT` 对接外部 OTLP 后端。

## 常用 API

- `GET /api/health` — 健康检查（LLM/遥测/沙箱/持久化/记忆/流后端状态）
- `GET /api/targets` — 查看已接入的真实目标环境（`postgres`、`redis`、`docker`、`jvm`、`git`）
- `POST /api/alerts/webhook` — 接收标准 **Prometheus Alertmanager / Grafana** 告警 Webhook
- `POST /api/chaos/pg-slow-query` / `POST /api/chaos/redis-big-keys` — 受控真实故障演练（注入真实 `pg_sleep` 慢查询 / Redis 测试热键）
- `GET /api/tools` / `GET /api/tools/route?query=...&topK=8` — 52 工具目录与 Hybrid Tool RAG 路由
- `POST /api/runs` / `GET /api/runs/{runId}` / `GET /api/runs/{runId}/stream` — 启动/查询/订阅 SSE 排障任务
- `GET /api/approvals` / `POST /api/approvals/{approvalId}/decision` — 高危写操作 HITL 人工审批（`409 Conflict` 防重）
- `GET /api/runs/{runId}/trace` / `POST /api/eval/benchmark` — 全链路 Trace 瀑布图与 30 用例对比评测

## 实测量化指标（PG17 + Redis Stack + JMeter 5.6.3）

- **30 用例对比评测（`full-tools` vs `tool-rag`）**：Token 节省 **`77.7%`**（`19,504 → 4,352`）、工具精确率 **`0.0808 → 0.5042`（6.2×）**、召回率 **`95.83%`**、通过率 **`30/30 (100%)`**、高危护栏拦截率 **`100%`**、平均耗时 **`364.5ms`**
- **JMeter 50 并发 × 20 循环压测**：`2,000` 请求、**`0%` 错误率**、**QPS `1,067.2/s`**、**`P50=2ms` / `P95=6ms` / `P99=9ms`**
- **Docker 容器预热池（`--network none`）**：单次隔离执行 **`191~216ms`**、高危命令 **`0ms` 拦截**、退出零残留

## 文档

- [系统架构设计](./ARCHITECTURE.md)
- [5 里程碑全量路线图](./ROADMAP.md)
- [简历量化数据与大厂面试通关手册（含框架对比）](./INTERVIEW_PREP.md)
