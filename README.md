# OpsPilot — 企业级微服务智能故障排查与应急处置 Agent 平台

基于 **Java 21 + Spring Boot 3.5 + Spring AI 1.1** 构建的生产级多模块 Agent 后端平台。面向微服务线上告警排障与安全止损场景，提供 **标准 MCP 2025-03-26 Streamable HTTP Server、Hybrid Tool RAG（BM25 + Ollama `nomic-embed-text` + RRF）、事务性 Outbox 审批宕机恢复、持久化执行事实表与 `UNKNOWN` 对账、Redis Pub/Sub 跨实例 SSE 实时广播、`pgvector` 长期记忆、三大真实故障靶场、诚实三套 Eval 体系与多站点 BYOK 模型聚合容灾**。

## 模块结构

- `opspilot-common` — 共享领域模型（`GraphState`、`CheckpointRecord(version)`、`ApprovalRequest`、`OutboxTask`、`ToolExecutionRecord`、`ToolExecutionStatus`、`AgentEvent`、`ToolDescriptor`）
- `opspilot-mcp-server` — 52 个运维工具目录 + **15 个只读真实诊断工具**标准 MCP Server（`POST /mcp`，Streamable HTTP Stateless）
- `opspilot-sandbox` — 安全诊断脚本执行沙箱（默认 `LocalMockSandboxExecutor`，Docker 模式复用 `eclipse-temurin:17-jre` 断网预热池）
- `opspilot-core` — Hybrid Tool RAG（BM25 + Ollama `nomic-embed-text` / 本地降级 + RRF + 规则兜底）、**事务性 Outbox + 租约 Worker**、**`DurableWriteToolExecutor` + 锁续期 Watchdog + `UNKNOWN` 对账**、**Redis Pub/Sub 跨实例 SSE 广播 + Redis Stream `Last-Event-ID` 补发**、三大真实故障靶场（PG 慢查询 / Redis 大 Key / Java 线程池耗尽）、多站点 BYOK 聚合容灾
- `opspilot-eval` — **三套独立诚实评测（零公式估算）**：① 5 策略检索消融 ② 真实大模型 Full-52 vs Top-K 对照 ③ 6 项工程可靠性回归
- `opspilot-app` — Spring Boot 3 应用入口、REST/SSE/MCP/Chaos/Eval API、极简亮/暗双色 Web Console（`static/index.html`）

## 快速启动

### 方式一：零依赖本地模式（H2 + 内存流 + Mock 模型，无需容器）

```powershell
cd f:\Project\opspilot
mvn clean package -B
java -jar opspilot-app\target\opspilot-app-1.0.0-SNAPSHOT.jar
```

> 确保使用 JDK 21（`JAVA_HOME=D:\JDK 21`）。访问 `http://localhost:8080` 即可体验完整流程。

### 方式二：完整真实环境（复用本机 PostgreSQL 17 + Redis Stack + Ollama）

```powershell
docker start postgres redis
# 连接凭证写在本地 .env（已被 .gitignore 忽略）
Get-Content .env | ForEach-Object { if ($_ -match '^([^#=]+)=(.*)$') { [System.Environment]::SetEnvironmentVariable($matches[1], $matches[2], 'Process') } }
java -jar opspilot-app\target\opspilot-app-1.0.0-SNAPSHOT.jar --spring.profiles.active=docker --server.port=8080
```

- Web Console：`http://localhost:8080`
- 标准 MCP 端点：`POST http://localhost:8080/mcp`（可直接接入 Cursor / Claude Desktop，或点击控制台「一键 MCP 协议自检」）
- 真实大模型：可在控制台「模型聚合中心」配置多个官方站点 / 中转站（API Key 仅存浏览器 `localStorage`，支持 `/v1/models` 拉取与 429/5xx 自动 Failover）

## 工具能力边界（诚实区分）

- **52 个目录工具**：覆盖 8 大运维域，用于验证大规模工具集下的 Hybrid Tool RAG 路由收益与离线评测。
- **15 个已直连真实环境并暴露于标准 MCP (`POST /mcp`) 的只读工具**：PostgreSQL（5）、Redis（3）、JVM / `ThreadPoolExecutor`（3）、Docker（2）、Git（2）。
- **3 个已直连真实环境但严格隔离在 HITL 审批流的高危写工具（不对外暴露于 MCP）**：`kill_slow_query`、`evict_cache_key`、`toggle_circuit_breaker`。
- 其余 34 个领域工具为离线评测与治理演示夹具（模拟实现）。

## 实测量化指标（100% 本机实测，零公式估算）

- **自动化测试**：7 个 Maven 模块 **`BUILD SUCCESS`**，**`51/51`** 测试全绿（含事务性 Outbox 5/5 宕机恢复、8 线程租约竞争、`UNKNOWN` 状态拦截、跨 Run `action_id` 去重、MCP 协议验收、Java 线程池熔断排空、SSE 去重交接）
- **工具检索消融（30 用例，Top-8，真实 Ollama `nomic-embed-text` 768d→1536d）**：
  - `BM25_ONLY`: `R@8=0.3783`, `MRR=0.4113`, `NDCG@8=0.2941` (`0.3ms`)
  - `VECTOR_ONLY (local-hash)`: `R@8=0.3467`, `MRR=0.4070`, `NDCG@8=0.2738` (`0.2ms`)
  - `VECTOR_ONLY (nomic-embed-text)`: `R@8=0.2867`, `MRR=0.4553`, `NDCG@8=0.2680` (`23.0ms`)
  - `HYBRID_LINEAR (nomic-embed-text)`: `R@8=0.4033`, `MRR=0.4342`, `NDCG@8=0.3117` (`0.2ms`)
  - `HYBRID_RRF (local-hash)`: `R@8=0.3533`, `MRR=0.3937`, `NDCG@8=0.2777` (`0.2ms`)
  - `HYBRID_RRF (nomic-embed-text)`: `R@8=0.3500`, `MRR=0.4717`, `NDCG@8=0.3015` (`0.2ms`)
  - **`HYBRID_RRF_WITH_RULES (nomic-embed-text)`**: **`R@8=1.0000`**, **`P@8=0.5250`**, **`MRR=0.5089`**, **`NDCG@8=0.6639`** (`0.2ms` cached)
- **零公式 30 用例真实执行对比（Full-52 vs Top-8，记忆隔离）**：`pass=100%`、`avgTokens` **`21,664.0 → 6,956.9`（实测节省 `67.9%`）**、精确率 **`0.0808 → 0.5250`（+6.5×）**、护栏合规率 **`100.0%`**
- **工程可靠性回归（6 项）**：**`6/6 (100.0%)`**
- **三大真实故障闭环**：PG 慢查询 (`pid` 实时取证 → 恢复 `active=0`)、Redis 大/热键 (`8.37M → 8.17M` 恢复验证)、Java `order-worker` 线程池饱和 (`active=4/4, queue=20/20, rejected=4`, Micrometer `queued=20.0` → 熔断排空恢复 `0/0`)
- **跨实例 SSE 广播**：双 JVM 实例（`:8080` + `:8081`）实测通过 **Redis Pub/Sub (`opspilot:pubsub:events`) + Redis Stream** 实时跨进程推送
- **JMeter 4 端点核心业务压测（50 并发 × 20 循环 = `4,000` 请求）**：
  - 总体：**`0 (0.00%)` 错误率**、`P50=5ms` / `P95=23ms` / `P99=208ms`
  - `POST /mcp (query_jvm_gc_stats)`：`P50=4ms` / `P95=16ms` / `P99=32ms`
  - `GET /api/runs (PG17)`：`P50=7ms` / `P95=24ms` / `P99=52ms`
  - `GET /api/outbox/tasks (PG17)`：`P50=6ms` / `P95=26ms` / `P99=113ms`
  - `GET /api/tools/route`：`P50=5ms` / `P95=27ms`（首波冷加载 `nomic-embed-text` 出现 60s 击穿尾延迟，后续缓存命中稳态 `5ms`，属于典型冷缓存惊群排查案例）
- **Docker 预热沙箱（`--network none`）**：单次隔离执行 **`191~216ms`**（均值 `135.7ms`），高危命令 `0ms` 拦截，退出 0 残留

## 文档

- [系统架构设计](./ARCHITECTURE.md)
- [路线图](./ROADMAP.md)
- [简历量化数据与大厂面试通关手册](./INTERVIEW_PREP.md)
