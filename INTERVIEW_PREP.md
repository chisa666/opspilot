# OpsPilot — 真实实测数据与大厂面试通关手册

> 本文档中所有指标均为本机真实环境（JDK 21 + PostgreSQL 17 `pgvector` + Redis Stack 7.2 + Ollama `nomic-embed-text` + Docker Warm Pool + Apache JMeter 5.6.3）实测数据，**零公式估算**，可直接经受源码审计与面试深挖。

---

## 一、 核心实测指标总表

| 维度 | 指标 | 实测值 | 验证方式 |
| :--- | :--- | :--- | :--- |
| **工程规模** | Maven 模块 & 测试 | 6 子模块，**51/51** 测试全绿 | `mvn clean package -B` |
| **MCP 工具边界** | 目录 / 暴露 / 隔离写 | **52** 目录 / **15** 标准 MCP 只读暴露（`POST /mcp`） / **3** 真实高危写（HITL 隔离） | `Milestone9McpProtocolVerificationTests` + 实机 15/15 |
| **审批宕机恢复** | Transactional Outbox | 审批提交后清缓存模拟宕机：**5/5 (100%) 恢复**；8 线程并发抢锁仅 **1** 胜出；过期租约可接管 | `Milestone10OutboxAndExecutionSafetyTests` + 真 PG17 |
| **写操作可靠性** | 执行事实表 + 对账 | `PENDING→EXECUTING→SUCCESS/FAILED/UNKNOWN` + Lua 锁续期 Watchdog + 跨 Run `action_id` 去重 | `DurableWriteToolExecutor` + `ToolExecutionReconciler` |
| **检索消融 (Top-8)** | 真实 `nomic-embed-text` vs Hash | `HYBRID_RRF` MRR **`0.4717`**（Hash `0.3937`，BM25 `0.4113`）；加规则后 **`R@8=1.0, P@8=0.525, NDCG@8=0.6639`** | `POST /api/eval/retrieval?topK=8` |
| **零公式 Eval** | Full-52 vs Top-8 (30 用例) | `pass=100%`，`avgTokens` **`21,664 → 6,957`（节省 `67.9%`）**，Precision **`0.0808 → 0.5250`（+6.5×）** | `POST /api/eval/benchmark`（记忆隔离） |
| **可靠性回归** | 6 项确定性检查 | **`6/6 (100.0%)`**（含空工具列表拒答、拒审零写、CAS 冲突、宕机恢复、SQL 拦截、参数校验） | `POST /api/eval/reliability` |
| **三大真实故障闭环** | PG / Redis / Java 线程池 | PG `pid` 终止后 `active=0`；Redis `8.37M→8.17M`；Java `order-worker` `4/4, q=20/20, rej=4` → 熔断排空 `0/0` | `ChaosLabService` + Micrometer + MCP |
| **跨实例 SSE** | Redis Pub/Sub + Stream | 双 JVM 实例（`:8080` + `:8081`）实测 B 执行 → Redis Pub/Sub → A 实时推送 SSE | `RedisPubSubEventBroadcaster` + 实机双实例 |
| **JMeter 压测** | 4 核心端点（4,000 请求） | **`0%` 错误率**，整体 `P50=5ms / P95=23ms`；`POST /mcp P99=32ms`；`PG /api/runs P99=52ms` | `perf/run-jmeter.ps1` |
| **Docker 沙箱** | 断网预热池 | 单次执行 **`191~216ms`**（avg `135.7ms`），高危命令 `0ms` 拦截，0 残留 | `eclipse-temurin:17-jre` |

---

## 二、 面试最核心的 5 个深度追问与稳健答法

### Q1. 审批通过后如果服务立刻宕机，任务会丢吗？会不会重复执行？
- **早期问题**：原先是“先 DB CAS 更新审批状态，再起裸虚拟线程执行”，一旦提交事务后立刻崩溃，审批单已 `APPROVED` 但任务卡在 `WAITING_APPROVAL`，恢复时还会撞 `idempotency_key` 唯一约束。
- **现在的方案（Transactional Outbox）**：
  1. `ApprovalService.decideAndEnqueueOutbox` 在**同一个 `@Transactional` 事务**里原子完成：CAS 更新 `approval_requests`、将 `agent_runs` 置为 `RUNNING`、向 `agent_outbox_tasks` 插入 `PENDING` 任务。
  2. `OutboxTaskWorker` 通过 `UPDATE ... WHERE status='PENDING' OR (status='CLAIMED' AND lease_until < NOW())` 多实例原子抢租约执行；启动时自动扫描超时 `EXECUTING` 记录标为 `UNKNOWN` 并补齐缺失的 Outbox 行。
  3. `graph_checkpoints` 引入每任务单调递增 `version`，恢复顺序严格确定。
  4. **实测**：清缓存模拟“审批提交后立刻宕机”从早期 `0/10` 提升至 **`5/5 (100%)`** 恢复完成。

### Q2. 外部运维工具已经执行成功，但本地还没写回 Redis 就崩了，怎么办？
- **单纯靠 Redis 锁不够**（30s 过期、写 Redis 前宕机、跨 Run 不同 `runId`）。
- **现在增加 DB 事实表 `tool_execution_records`**：
  - 状态机：`PENDING → EXECUTING → SUCCESS / FAILED / UNKNOWN`。
  - **执行前**落库 `PENDING → EXECUTING`；执行中由虚拟线程 Watchdog 按 `TTL/3` 通过 **Lua 脚本续期锁**；发生异常中断立刻转 **`UNKNOWN`**。
  - **重试前先对账**（`ToolExecutionReconciler`）：对 `kill_slow_query` 查 `pg_stat_activity`、对 `evict_cache_key` 查 Redis `EXISTS`、对 `toggle_circuit_breaker` 查开关状态；确认已生效直接对账为 `SUCCESS` 跳过重复执行，无法确认则拒绝盲目重试交人工确认。
  - **跨 Run 业务去重**：额外维护不带 `runId` 的 `action_id = toolName:sha256(canonicalArgs)`，在时间窗内阻止重复告警重复止损。

### Q3. 你怎么证明 Tool RAG 真的降低了成本、提升了效果（而不是公式算的）？
- 我们彻底删掉了估算公式，把 Eval 拆成三套独立评测，并让 `SimulatedLlmClient` 严格只能调用 `availableTools`（空工具列表直接安全拒答）：
  1. **检索消融（30 用例，真实 `nomic-embed-text`）**：对比 `BM25_ONLY`、`VECTOR_ONLY`、`HYBRID_LINEAR`、`HYBRID_RRF`、`HYBRID_RRF_WITH_RULES`；实测神经向量将 `HYBRID_RRF` MRR 从 `0.3937`（Hash）/ `0.4113`（BM25）提升到 **`0.4717`**，而纯向量在中英混杂告警上召回偏弱（`R@8=0.2867`），叠加领域规则后达到 `R@8=1.0, NDCG@8=0.6639`。
  2. **零公式真实执行对比**：`Full-52` 与 `Top-8` 都真实走完编排与记忆隔离，实测平均 Token 从 **`21,664 → 6,957`（节省 `67.9%`）**，精确率 **`0.0808 → 0.5250`（+6.5×）**。
  3. **可靠性回归（6/6）**：专门验证拒审零写、CAS 冲突、Outbox 恢复、SQL 拦截、空工具拒答。

### Q4. 多实例部署时，浏览器连在 A 实例，Agent 跑在 B 实例，SSE 怎么实时收到？
- 单独用 Redis Stream 只能做历史存储和断线补发；多实例竞争消费组会导致只有部分实例收到消息。
- **广播 + 补发双通道设计**：
  - `RedisStreamEventStore` 负责持久化序列号（`INCR opspilot:seq:{runId}`）与 `XADD` 历史流（支撑 `Last-Event-ID` 补发）。
  - `RedisPubSubEventBroadcaster` 负责向 `opspilot:pubsub:events` 频道广播，所有实例均订阅并推送给本机连接。
  - `SseEventHub` 为每个 `SseEmitter` 维护 `AtomicLong lastSentSeq`，在加锁下丢弃 `sequence <= lastSentSeq` 的事件，彻底消除补发与实时广播交接时的重复或乱序；并带 25s 心跳保活和死连接清理。

### Q5. 压测时发现了什么真实性能瓶颈？
- 在 **50 并发 × 20 循环 = 4,000 请求** 的 4 核心端点 JMeter 压测中，`POST /mcp` (`P99=32ms`)、`GET /api/runs` (`P99=52ms`)、`GET /api/outbox/tasks` (`P99=113ms`) 全部零错误且非常稳定；但 **`GET /api/tools/route` 出现了 60s 尾延迟**（`P50=5ms, P95=27ms, P99=60024ms`）。
- **根因**：首波 50 个并发请求同时打到未预热的 `nomic-embed-text` query 向量接口，形成**冷缓存惊群（Cache Stampede）**，触发 60s 超时后才完成缓存填充；稳态缓存命中仅 `5ms`。下一步优化方案是：启动预热 + `singleflight` 合并并发同 Query 的向量计算 + 对查询向量请求设更短超时快速降级本地哈希。
