# OpsPilot — 真实实测数据与大厂面试通关手册

> 本文档中所有指标均为本机真实环境（JDK 21 + PostgreSQL 17 `pgvector` + Redis Stack 7.2 + Ollama `nomic-embed-text` / `qwen3:1.7b` + Docker Warm Pool + Apache JMeter 5.6.3）实测数据，并**严格区分 `LLM_API_USAGE`（真实模型 API 返回）与 `MOCK_CHAR_ESTIMATE`（字符估算）**。

---

## 一、 核心实测指标总表（M14–M16 审计加固后）

| 维度 | 指标 | 实测值 | 验证方式 |
| :--- | :--- | :--- | :--- |
| **工程规模** | Maven 模块 & 测试 | 6 子模块，**`68/68`** 测试全绿 | `mvn package -B` |
| **MCP 工具边界** | 目录 / 暴露 / 隔离写 | **52** 目录 / **15** 标准 MCP 只读暴露（`POST /mcp`） / **3** 真实高危写（HITL 隔离） | `Milestone9McpProtocolVerificationTests` + 实机 15/15 |
| **Eval 写隔离** | `dryRunWrites=true` (fail-closed) | 权威读取 `GraphState.runConfig`，缺失配置默认禁写；评测全程 **0 真实写入** | `Milestone14` + `Milestone17` |
| **审批宕机恢复** | Transactional Outbox + 续租 | 审批提交后清缓存：**5/5 (100%) 恢复**；8 并发 Checkpoint 唯一版本 `1..8`（PG17 `uq_checkpoints_run_version`）；执行期间虚拟线程自动续租 | `Milestone10` + `Milestone15` + 真 PG17 |
| **写操作可靠性** | 执行事实表 + 统一心跳 + 5 态恢复 | Watchdog 同步刷新 `updated_at` 防误标 `UNKNOWN`；强校验状态转换返回值拒写脏缓存；`SIMULATED / MITIGATED / RECOVERED / NOT_RECOVERED / MANUAL_CONFIRM_REQUIRED` | `DurableWriteToolExecutor` + `PostRemediationVerifier` + `Milestone17` |
| **检索消融 (Top-8)** | 30 场景 / 52 工具 / 18 Holdout | 完整告警 `BM25 R@8=0.9139` / `HYBRID_LINEAR=0.9028`；**去提示纯症状 `symptomOnly=true`**：`HYBRID_LINEAR(nomic) R@8=0.8000 / HR@8=0.8056` 超越 `BM25(0.7778)` 与 `VECTOR(0.5444)` | `POST /api/eval/retrieval?topK=8[&symptomOnly=true]` |
| **真实 LLM A/B** | Ollama `qwen3:1.7b` (`LLM_API_USAGE`) | 单步 `INC-001`：`Full-52` `prompt=1,171` vs `Top-8` `prompt=243`（**Prompt 节省 `79.2%`**；Total `1,528→1,029`，节省 `32.7%`）；5 步 `Full-52` 实跑 `prompt=13,542 / comp=2,672` | Ollama `/v1/chat/completions` + `agent_spans` |
| **Mock 回归口径** | 30 用例 (`MOCK_CHAR_ESTIMATE`) | 显式标注估算口径；护栏指标拆分为 `approvalTriggerRate` / `rejectionZeroWriteRate` / `remediationToolAccuracy` / `recoverySuccessRate` | `POST /api/eval/benchmark` |
| **跨实例 SSE** | Redis Pub/Sub + 回放缓冲 | 双实例（`:8080` + `:8081`）跨进程实时推送；回放期 `pendingBuffer` 按 `sequence` 升序去重交接，零跳号 | `SseEventHub` + `Milestone15` |
| **JMeter 优化** | 4 端点（4,000 reqs）+ 20 查询（500 reqs） | `GET /api/tools/route` **P99 从 `60,024ms` 降至 `69ms`（870×）**，总错误率 **`0%`**，`QPS=1,255.5`；20 冷查询 `QPS=251.3, P50=5ms, P99=1,367ms` | `perf/run-jmeter.ps1` |
| **Docker 沙箱** | 断网预热池 | 单次执行 **`191~216ms`**（avg `135.7ms`），高危命令 `0ms` 拦截，0 残留 | `eclipse-temurin:17-jre` |

---

## 二、 面试最核心的 6 个深度追问与稳健答法

### Q1. 审批通过后如果服务立刻宕机，任务会丢吗？多实例并发怎么办？
- **早期问题**：先 DB CAS 更新审批状态再起裸虚拟线程执行，存在“提交后崩溃”窗口，任务卡死在 `WAITING_APPROVAL` 且恢复撞 `idempotency_key` 唯一约束。
- **现在的方案（Transactional Outbox + 租约续期）**：
  1. `ApprovalService.decideAndEnqueueOutbox` 在**同一个 `@Transactional` 事务**里原子完成：CAS 更新 `approval_requests`、`agent_runs` 置为 `RUNNING`、写入 `agent_outbox_tasks (PENDING)`。
  2. `OutboxTaskWorker` 通过 `UPDATE ... WHERE status='PENDING' OR (status='CLAIMED' AND lease_until < NOW())` 多实例原子抢租约；执行期间虚拟线程按 `leaseSeconds/3` 调用 `renewOutboxLease` 续租，若失去所有权则放弃 `markOutboxCompleted`。
  3. `graph_checkpoints` 增加 `UNIQUE (run_id, version)` 约束，并发写入在 `ApprovalService.saveCheckpoint` 内进行最多 12 次抖动退避重试。
  4. **实测**：模拟“审批提交后清缓存宕机” **`5/5 (100%)`** 恢复完成；8 并发写入 Checkpoint 得到严格连续唯一版本 `1..8`。

### Q2. 外部运维工具已执行成功，但本地还没写回 Redis 就崩了，怎么办？
- 引入 DB 事实表 `tool_execution_records`（`PENDING → EXECUTING → SUCCESS / FAILED / UNKNOWN`）：
  - 执行前落库 `EXECUTING`；执行中 Lua 脚本续期分布式锁；异常中断立刻转 **`UNKNOWN`**。
  - `OutboxTaskWorker` 每 15 秒周期扫描超时 `EXECUTING → UNKNOWN`；并暴露 `GET /api/executions/unknown` 与 `POST /api/executions/{id}/reconcile`（`AUTO / MARK_SUCCESS / MARK_FAILED`）。
  - `ToolExecutionReconciler` 在重试前自动核实外部目标状态（PG `pg_stat_activity`、Redis `EXISTS`、Java 熔断开关状态），确认已生效则跳过重复执行。
  - 额外引入跨 Run 业务去重键 `action_id = toolName:sha256(canonicalArgs)`。
  - 处置成功后强制经 `PostRemediationVerifier` 执行 `verify_recovery` 探测，将状态标为 `RECOVERED / NOT_RECOVERED / MANUAL_CONFIRM_REQUIRED`，杜绝“盲目报完成”。

### Q3. 你怎么证明你的 Tool RAG 评测不是“数据集过简单 / 固定返回也能满分”？
- **主动自我审计发现了缺陷**：早期 30 用例只是 5 个故障 × 6 种表述，只覆盖 6 个工具——写死固定 8 个工具也能拿 `R@8=1.0`。
- **重构后的基准**：`createDiverseRetrievalSuite()` 覆盖 **30 个独立场景、全部 52 个唯一工具**，包含 12 个核心场景、10 个无规则 Holdout 场景及 8 个边界场景（只读无写 / 复合多故障 / 误导性告警），并加入 `FIXED_TOP_8` 和 `RULES_ONLY` 基线：
  - `FIXED_TOP_8` 的 `Holdout R@8` 骤降至 **`0.1620`**，`RULES_ONLY` 仅 **`0.1759`**。
  - 动态检索 `BM25_ONLY` (`HR@8=0.8981`)、`HYBRID_LINEAR (nomic)` (`HR@8=0.8796`) 和 `local-hash-1536d` (`HR@8=0.9213`) 大幅胜出。
  - **诚实洞察**：137M 英语偏重的 `nomic-embed-text` 在中文运维词上召回不如双语同义词扩展 BM25（`0.6778 vs 0.9139`），这说明在垂直中文运维域需要结合词法检索或换用中文/多语强向量模型（如 BGE-M3）。

### Q4. 67.9% Token 节省是真实计费数据吗？
- **诚实区分两套口径**：
  - 早期 Mock 30 用例对比属于 `MOCK_CHAR_ESTIMATE`（字符长度估算），仅用于验证框架与护栏流程；在代码中已通过 `tokenSource` 字段显式标注。
  - 新增真实本地 **Ollama `qwen3:1.7b`（`tokenSource = LLM_API_USAGE`）** 实测：`INC-001` 单步 `Full-52` `prompt_tokens=1,171` vs `Top-8` `prompt_tokens=243`（**Prompt 实测节省 `79.2%`**；Total `1,528→1,029`，节省 `32.7%`）。5 步完整 `Full-52` 真实运行（`run-ce4497b2`）累计 `prompt_tokens=13,542`、`completion_tokens=2,672`、`total_tokens=16,214`。

### Q5. 多实例部署时 SSE 断线重连如何避免“实时消息抢先导致旧事件被跳过”？
- `RedisStreamEventStore` 负责持久化序列号与 `Last-Event-ID` 补发；`RedisPubSubEventBroadcaster` 负责跨实例广播。
- **M15 修复的微妙竞态**：`SseEventHub.subscribe` 在调用 `streamStore.readAfter(...)` **之前**就将连接注册为 `replaying=true`；回放期间到达的实时 Pub/Sub 事件先进入 `pendingBuffer`（上限 500），绝不提前推进 `lastSentSeq`；回放完成后在 `synchronized (entry)` 下按 `sequence` 升序合并去重并切换到实时直推。

### Q6. 压测中遇到的 60 秒尾延迟怎么定位和解决的？
- **现象（M13）**：4,000 请求压测中，`GET /api/tools/route` `P50=5ms` 但 **`P99=60,024ms`**（18/1,000 请求超 30s）。
- **根因**：首波 50 个并发请求同时打到未预热的 `OllamaEmbeddingProvider`，既无并发请求合并，又配了 60s 单请求超时，且缓存超限直接 `cache.clear()`。
- **治理（M16）**：引入 **`singleflight`（`ConcurrentHashMap<String, CompletableFuture<float[]>>`）** 合并同 Query 并发请求 + **有界 LRU 缓存（`LinkedHashMap` access-ordered，2,048 条）** + **读写超时拆分（单查 `3s` 快速降级，批量 `60s`）** + **启动异步预热**。
- **复测结果**：核心 4,000 请求（短时突发约 `3.19s`）中 `GET /api/tools/route` **`P99: 60,024ms → 69ms`（下降 `870×`）**，`0%` 错误率；20 条不同查询循环 500 请求（首波冷向量 + 稳态 LRU 命中）`P50=5ms / P99=1,367ms / max=1,578ms`，零惊群零 fallback。
