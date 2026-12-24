# OpsPilot — 企业级微服务智能故障排查与应急处置 Agent 平台

基于 **Java 21 + Spring Boot 3.5 + Spring AI 1.1** 构建的多模块 Agent 后端平台。面向微服务线上告警排障与安全止损场景，提供 **标准 MCP 2025-03-26 Streamable HTTP Server、Hybrid Tool RAG（BM25 + Ollama `nomic-embed-text` + RRF + `singleflight`/LRU 防惊群缓存）、事务性 Outbox 审批宕机恢复、自动恢复探测闭环、持久化执行事实表与 `UNKNOWN` 对账、Redis Pub/Sub 跨实例 SSE 广播与回放缓冲、`pgvector` 长期记忆、三大真实故障靶场、诚实三套 Eval 体系与多站点 BYOK 模型聚合容灾**。

## 模块结构

- `opspilot-common` — 共享领域模型（`GraphState(runConfig, recoveryStatus, recoveryEvidence)`、`CheckpointRecord(version)`、`ApprovalRequest`、`OutboxTask`、`ToolExecutionRecord`、`ToolExecutionStatus`、`AgentEvent`、`ToolDescriptor`）
- `opspilot-mcp-server` — 52 个运维工具目录 + **15 个只读真实诊断工具**标准 MCP Server（`POST /mcp`，Streamable HTTP Stateless）
- `opspilot-sandbox` — 安全诊断脚本执行沙箱（默认 `LocalMockSandboxExecutor`，Docker 模式复用 `eclipse-temurin:17-jre` 断网预热池）
- `opspilot-core` — Hybrid Tool RAG（BM25 + Ollama `nomic-embed-text` / `singleflight` + 2048 有界 LRU + 3s 短超时降级 + 启动预热）、**事务性 Outbox + 租约续期心跳 Worker**、**`PostRemediationVerifier` 自动恢复探测**、**`DurableWriteToolExecutor` + 锁续期 Watchdog + `UNKNOWN` 周期扫描与人工对账**、**Redis Pub/Sub 跨实例 SSE 广播 + 回放缓冲防乱序**、三大真实故障靶场（PG 慢查询 / Redis 大 Key / Java 线程池耗尽）、多站点 BYOK 聚合容灾
- `opspilot-eval` — **诚实三套独立评测体系（严格隔离写操作 `dryRunWrites=true`）**：① 30 场景 / 52 工具 / 18 unruled holdout 七策略检索消融（含 `FIXED_TOP_8`、`RULES_ONLY` 基线） ② 真实模型 `Full-52 vs Top-8` A/B 对照（显式区分 `tokenSource = LLM_API_USAGE` vs `MOCK_CHAR_ESTIMATE`） ③ 6 项工程可靠性回归
- `opspilot-app` — Spring Boot 3 应用入口、REST/SSE/MCP/Chaos/Eval/Reconcile API、极简亮/暗双色 Web Console（`static/index.html`）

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

## 核心可靠性与评测保障（M14–M17 封版加固）

- **Eval 写入彻底隔离（`dryRunWrites=true`，权威 fail-closed）**：`GraphState.runConfig` 为执行模式的权威来源，失败后恢复与缓存命中均强制重建选项；配置缺失时默认 **fail-closed（`dryRunWrites=true`）** 禁止真实写操作。隔离运行记录 `dryrun:` 前缀并跳过跨 Run 生产去重窗；且若模型提议的处置工具与预期不一致，Eval 会显式 **拒绝** 审批。
- **5 态恢复验证闭环（`PostRemediationVerifier`）**：`诊断 → 审批 → 执行 → verify_recovery 探测 → SIMULATED / MITIGATED / RECOVERED / NOT_RECOVERED / MANUAL_CONFIRM_REQUIRED`（dry-run/模拟模式返回 `SIMULATED`，Java 线程池熔断 `OPEN` 且队列排空返回 `MITIGATED`，关闭熔断并通过真实业务探针才返回 `RECOVERED`）。
- **分布式恢复与执行事实一致性**：
  - `graph_checkpoints` 添加 `CONSTRAINT uq_checkpoints_run_version UNIQUE (run_id, version)`（本地 PG17 已重编号迁移 1,102 条历史记录）+ `ApprovalService.saveCheckpoint` 12 次抖动退避重试。
  - `OutboxTaskWorker` 在执行期间通过虚拟线程按 `leaseSeconds/3` 自动续租并校验 `worker_id` 所有权，且每 15s 周期扫描超时 `EXECUTING → UNKNOWN`。
  - **`DurableWriteToolExecutor` 统一心跳与强状态转换校验**：Watchdog 续期 Redis 锁的同时调用 `touchToolExecutionHeartbeat` 刷新 `tool_execution_records.updated_at`（避免健康长任务被扫描器误标 `UNKNOWN`）；所有 `transitionToolExecutionStatus(...)` 严格检查返回值，若状态已被外部变更（如对账或转 `UNKNOWN`），**绝不覆盖 Redis 幂等缓存**。
  - `SseEventHub` 在 `readAfter` 历史回放期间缓存实时 Pub/Sub 事件（`pendingBuffer`），回放完成后按 `sequence` 升序去重交接，消除旧序号被跳过风险。
  - 新增 `GET /api/executions/unknown` 与 `POST /api/executions/{executionId}/reconcile`（支持 `AUTO / MARK_SUCCESS / MARK_FAILED`）。

## 工具能力边界（诚实区分）

- **52 个目录工具**：覆盖 8 大运维域，用于验证大规模工具集下的 Hybrid Tool RAG 路由收益与离线评测。
- **15 个已直连真实环境并暴露于标准 MCP (`POST /mcp`) 的只读工具**：PostgreSQL（5）、Redis（3）、JVM / `ThreadPoolExecutor`（3）、Docker（2）、Git（2）。
- **3 个已直连真实环境但严格隔离在 HITL 审批流的高危写工具（不对外暴露于 MCP）**：`kill_slow_query`、`evict_cache_key`、`toggle_circuit_breaker`。
- 其余 34 个领域工具为离线评测与治理演示夹具（模拟实现）。

## 实测量化指标（诚实区分 `LLM_API_USAGE` 与 `MOCK_CHAR_ESTIMATE`）

### 1. 自动化测试
- 7 个 Maven 模块 **`BUILD SUCCESS`**，**`68/68`** 测试全绿（覆盖 M14 写隔离/拒审/52 工具检索基准、M15 自动恢复探测/8 并发 Checkpoint 唯一版本/SSE 回放缓冲/`UNKNOWN` 扫描与人工对账/Outbox 续租、M16 `singleflight` 合并/有界 LRU/短超时快速降级、M17 fail-closed 隔离恢复/超 2× 租约 DB 心跳防误标/执行期间并发转 `UNKNOWN` 拒绝覆盖缓存/5 态恢复判定/去提示检索接口）。

### 2. 工具检索消融（30 个独立场景 / 覆盖全部 52 个工具 / 18 个 unruled Holdout，Top-8）
实机环境：Ollama `nomic-embed-text`（768d→1536d），零 Fallback：

| 策略 | Embedding | Recall@8 | Precision@8 | MRR | NDCG@8 | Holdout R@8 | Holdout MRR | Holdout NDCG | 均耗时 |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `FIXED_TOP_8` | `nomic-embed-text` | 0.2639 | 0.1208 | 0.3684 | 0.2270 | **0.1620** | 0.2708 | 0.1486 | 0.2ms |
| `RULES_ONLY` | `nomic-embed-text` | 0.3306 | 0.1542 | 0.3583 | 0.2654 | **0.1759** | 0.2454 | 0.1495 | 0.3ms |
| `BM25_ONLY` | — | **0.9139** | 0.4042 | **1.0000** | **0.9234** | **0.8981** | 1.0000 | 0.9150 | 0.1ms |
| `VECTOR_ONLY` | `nomic-embed-text` | 0.6778 | 0.3000 | 0.8883 | 0.6752 | 0.6713 | 0.8694 | 0.6589 | 90.2ms |
| `HYBRID_LINEAR` | `nomic-embed-text` | **0.9028** | 0.4000 | **1.0000** | 0.9229 | **0.8796** | 1.0000 | 0.9103 | 0.1ms |
| `HYBRID_RRF` | `nomic-embed-text` | 0.8333 | 0.3708 | 0.9567 | 0.8233 | 0.7778 | 0.9722 | 0.7959 | 0.1ms |
| `HYBRID_RRF_WITH_RULES` | `nomic-embed-text` | 0.8250 | 0.3667 | 0.9583 | 0.8215 | 0.7639 | 0.9722 | 0.7861 | 0.1ms |
| `VECTOR_ONLY` | `local-hash-1536d` | 0.9278 | 0.4083 | 1.0000 | 0.9260 | 0.9213 | 1.0000 | 0.9241 | 0.2ms |
| `HYBRID_RRF` | `local-hash-1536d` | 0.9250 | 0.4083 | 1.0000 | 0.9303 | 0.9167 | 1.0000 | 0.9249 | 0.2ms |

> **诚实结论**：重构后的 30 场景 / 52 工具基准彻底打破了早期 6 工具数据集上“写死固定 8 个工具也能拿满分”的假象（`FIXED_TOP_8` 的 Holdout Recall@8 仅 `0.1620`）。同时实测表明，英语偏重的 137M `nomic-embed-text` 在中文运维术语上弱于双语同义词扩展的 BM25 / 本地哈希；通过混合检索可在保留向量泛化能力的同时维持约 `0.88–0.90` 的 Holdout 召回率。

#### 2b. 纯症状去提示消融（`POST /api/eval/retrieval?topK=8&symptomOnly=true`，零 fallback）
去掉「，请… / ，需…」等操作提示，仅保留原始故障症状，更贴近真实告警：

| 策略 | Embedding | Recall@8 | Holdout R@8 | MRR | NDCG@8 |
| :--- | :--- | ---: | ---: | ---: | ---: |
| `FIXED_TOP_8` | `nomic-embed-text` | 0.2639 | 0.1620 | 0.3684 | 0.2270 |
| `RULES_ONLY` | `nomic-embed-text` | 0.3056 | 0.1759 | 0.3600 | 0.2517 |
| `BM25_ONLY` | — | 0.7778 | 0.7685 | 1.0000 | 0.8014 |
| `VECTOR_ONLY` | `nomic-embed-text` | 0.5444 | 0.5602 | 0.8667 | 0.5814 |
| **`HYBRID_LINEAR`** | `nomic-embed-text` | **0.8000** | **0.8056** | **1.0000** | **0.8170** |
| `HYBRID_RRF` | `nomic-embed-text` | 0.7333 | 0.7222 | 0.9083 | 0.7191 |
| `HYBRID_RRF_WITH_RULES` | `nomic-embed-text` | 0.7389 | 0.6898 | 0.9111 | 0.7219 |
| `VECTOR_ONLY` | `local-hash-1536d` | 0.7639 | 0.7731 | 0.9733 | 0.7677 |
| `HYBRID_RRF` | `local-hash-1536d` | 0.7806 | 0.7870 | 0.9833 | 0.7927 |

> 去掉操作提示后，**`HYBRID_LINEAR (nomic)` 以 `R@8=0.8000 / Holdout R@8=0.8056` 同时超过纯 `BM25_ONLY`（`0.7778`）和纯 `VECTOR_ONLY`（`0.5444`）**，证明混合检索在信息不完整的真实告警下具有明确优势。

### 3. Token 对比（严格区分真实 API `usage` 与 Mock 估算）
- **真实本地 Ollama `qwen3:1.7b` 单步对照（`tokenSource = LLM_API_USAGE`，`INC-001`）**：
  - `Full-52 (52 tools)`：`prompt_tokens=1,171`、`completion_tokens=357`、`total_tokens=1,528`（`23,187ms`）
  - `Top-8 (8 tools)`：`prompt_tokens=243`、`completion_tokens=786`、`total_tokens=1,029`（`31,320ms`）
  - **Prompt Token 实测节省 `79.2%`**；Total Token 节省 `32.7%`（注：`qwen3:1.7b` 在 `Top-8` 下输出了更长的推理文本）。
- **真实多步 OpsPilot `Full-52` 实跑（`run-ce4497b2`，`qwen3:1.7b`，`dryRunWrites=true`，0 真实写入）**：5 步后触发 `hitl_pause:kill_slow_query`，真实 API 累计 `prompt_tokens=13,542`（均 `2,708.4/step`）、`completion_tokens=2,672`、`total_tokens=16,214`。
- **Mock 30 用例回归（`tokenSource = MOCK_CHAR_ESTIMATE`，仅验证编排与护栏逻辑，非真实计费）**：`avgTokens` 按字符估算法 `21,664 → 6,957`，拆分返回 `approvalTriggerRate`、`rejectionZeroWriteRate`、`remediationToolAccuracy`、`recoverySuccessRate`。

### 4. JMeter 压测（M16 `singleflight` + 有界 LRU + 3s 短超时 + 启动预热）
- **优化前后对比（`GET /api/tools/route`，核心 4 端点 4,000 请求，50 并发 × 20 循环）**：
  - 优化前（M13）：`P50=5ms` / `P95=27ms` / **`P99=60,024ms`**（首波冷缓存惊群击穿）
  - **优化后（M16）**：总体 **`0 (0.00%)` 错误率**、`QPS=1,255.5`、`P50=16ms`、`P95=80ms`、`P99=199ms`；**`GET /api/tools/route` P99 降至 `69ms`（下降 `870×`，`max=345ms`）**、`POST /mcp P99=205ms`、`GET /api/runs (PG17) P99=210ms`、`GET /api/outbox/tasks (PG17) P99=210ms`。
- **20 条不同查询循环压测（`perf/queries.csv`，50 并发 × 10 循环 = 500 请求，每条重复 25 次）**：
  - **`0 (0.00%)` 错误率**、`QPS=251.3`、`P50=5ms`、`P95=712ms`、`P99=1,367ms`、`max=1,578ms`（首波 20 条冷向量实时走 Ollama `nomic-embed-text` + 稳态 LRU 命中，无惊群、无超时、无 fallback）。
  - *压测边界说明*：核心 4 端点压测总时长约 `3.19s`，属短时突发验证；跨轮对比中 MCP / PG 接口尾延迟受并发共享 CPU 波动（`32~113ms → 205~210ms`），不等同于 10 分钟长稳吞吐压测结论。

### 5. 其他实测能力
- **三大真实故障闭环**：PG 慢查询 (`pid` 实时取证 → 恢复 `active=0`)、Redis 大/热键 (`8.37M → 8.17M` 恢复验证)、Java `order-worker` 线程池饱和 (`active=4/4, queue=20/20, rejected=4`, Micrometer `queued=20.0` → 熔断排空恢复 `0/0`)
- **跨实例 SSE 广播**：双 JVM 实例（`:8080` + `:8081`）实测通过 **Redis Pub/Sub (`opspilot:pubsub:events`) + Redis Stream** 实时跨进程推送
- **Docker 预热沙箱（`--network none`）**：单次隔离执行 **`191~216ms`**（均值 `135.7ms`），高危命令 `0ms` 拦截，退出 0 残留

## 文档

- [系统架构设计](./ARCHITECTURE.md)
- [路线图](./ROADMAP.md)
- [简历量化数据与大厂面试通关手册](./INTERVIEW_PREP.md)
