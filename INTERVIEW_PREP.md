# OpsPilot — 简历量化数据、架构对比与大厂面试通关手册

> 本文档中所有性能、评测、延迟、并发指标均为本机真实环境（JDK 21 + PostgreSQL 17 `pgvector` + Redis Stack 7.2 + Docker Warm Pool + Apache JMeter 5.6.3）实测数据，可直接用于简历与面试复盘。

---

## 一、 核心实测指标汇总（可直接写进简历）

| 维度 | 指标 | 实测值 | 验证来源 |
| :--- | :--- | :--- | :--- |
| **工程规模** | Maven 多模块 | **6 个子模块**，18/18 自动化测试全绿 | `mvn clean package` |
| **MCP 工具治理** | 企业运维工具目录 | **52 个**（覆盖 8 大域 + 三级风险分级） | `OpsToolCatalogFactory` |
| **Hybrid Tool RAG** | Token 节省率（52 → Top-8） | **77.7%**（`19,504.2` → `4,352.0` tokens/case） | 30 用例真实 PG17+Redis Eval |
| **Hybrid Tool RAG** | 工具精确率 / 召回率 | Precision **`0.0808 → 0.5042`**（+6.2×），Recall **`95.83%`** | 30 用例对比评测 |
| **端到端排障** | 准确率 / 平均耗时 | **`30/30 (100%)`**，平均 **`364.5ms`**（含真实 DB/Redis） | 30 用例 Benchmark（总耗时 `11.2s`） |
| **安全护栏** | 高危写操作拦截率 | **`100.0%`**（SQL CAS 防重 `409 Conflict`） | 30 用例 + `Milestone2GovernanceTests` |
| **Context 压缩** | 噪声日志压缩率 | **> 70%**（保留 ERROR/WARN/SQL 高信噪比行） | `Milestone4MemoryAndSandboxTests` |
| **长期记忆** | `pgvector` HNSW 检索 | 1536 维语义检索（`sim=0.6175`）+ 自动 `superseded_by` 冲突消解 | 真实 PostgreSQL 17 实表验证 |
| **隔离沙箱** | Docker 容器预热池 | 单次执行 **`191~216ms`**（avg `135.7ms`），高危命令 **`0ms` 拦截**，退出 **0 残留** | `eclipse-temurin:17-jre` (`--network none`) |
| **高并发压测** | JMeter 50 并发 × 20 循环 | **`2,000` 请求，0% 错误率，QPS `1,067.2/s`，P50 `2ms` / P95 `6ms` / P99 `9ms`** | `perf/opspilot-loadtest.jmx` |

---

## 二、 简历话术模板（二选一，按目标岗位微调）

### 版本 A：偏 Java 后端实习岗（突出并发、一致性、持久化、压测）
> **OpsPilot — 企业级微服务智能排障与应急处置 Agent 平台（Java 21 / Spring Boot 3 / PostgreSQL pgvector / Redis Stack）**  
> GitHub: `https://github.com/chisa666/opspilot`
> * **高并发与流式网关**：基于 JDK 21 虚拟线程 + SSE + **Redis Stream**（`opspilot:stream:*`）实现高并发流式事件推送与 `Last-Event-ID` 断线增量补发；JMeter 50 并发压测下 `2,000` 请求 **0% 错误率，QPS `1,067/s`，P99 `9ms`**。
> * **状态机持久化与宕机恢复**：设计双模式 JDBC（PostgreSQL 17 `JSONB` / H2）Checkpoint 存储，每次节点流转落库完整 `GraphState` 快照，支持进程重启后从断点无损恢复；通过 **SQL CAS 原子审批** + **Redis 分布式锁（`SET NX EX` + Lua 原子释放）** + 幂等键缓存彻底消除高危写操作重复执行风险。
> * **MCP 工具治理与评测闭环**：构建 52 工具的 Hybrid Tool RAG 路由（BM25 + 1536d 向量 + RRF），在 30 用例对比评测中 **Token 消耗降低 `77.7%`，工具精确率提升 6.2×，高危写操作拦截率 `100%`**；基于 Docker 容器预热池（`--network none` + 资源限额）实现 `191~216ms` 隔离脚本执行；定位并修复 HITL 挂起时的并发状态可见性竞态 Bug（评测耗时从 `210.6s` 降至 `11.2s`，通过率 `33.3% → 100%`）。

### 版本 B：偏 Agent / AI 应用开发实习岗（突出 Harness、RAG、记忆、Eval）
> **OpsPilot — 生产级 AIOps 智能体编排与工具治理平台（Java 21 / Spring AI 1.1 / MCP / pgvector / Redis）**  
> GitHub: `https://github.com/chisa666/opspilot`
> * **Agent Runtime & 可控编排**：自研具备 **HITL 高危人工审批中断/恢复、死循环检测、Token 预算上限熔断、连续工具失败熔断与 LLM 瞬时重试** 的持久化编排内核，所有 52 个运维工具按 `READ_ONLY / LOW_RISK_WRITE / HIGH_RISK_WRITE` 三级风险治理。
> * **Tool RAG 与 Context Engineering**：实现 BM25 + 1536 维语义向量 + RRF 融合的动态工具路由（52 → Top-8），**Prompt Schema Token 降低 `77.7%`，召回率 `95.83%`**；实现超长日志去重压缩（**> 70%**）+ 滑动窗口摘要，以及基于 `pgvector` HNSW 的分层记忆检索与 `superseded_by` **新旧事实冲突消解**。
> * **全链路可观测与自动化 Eval**：落库 `agent_traces` / `agent_spans`（TTFT、延迟、美元成本归因），实现零副作用 **Record & Replay 离线回放**与 30 用例 `full-tools vs tool-rag` 对比 Benchmark，端到端通过率 **`100%`**，平均耗时 **`364.5ms`**。

---

## 三、 高频大厂面试题与参考回答（Top 10）

### 1. 这个项目是借鉴了 `AgentScope-Java` 吗？和 `Spring AI Alibaba` / `LangGraph` / `Eino` 有什么区别？
* **坦诚回答**：没有直接拷贝或依赖 `AgentScope-Java` 源码，而是在 **Spring AI 1.1**（对接 OpenAI 兼容模型与 `@Tool` / MCP Server WebMVC 规范）之上**从零自研了一套轻量生产级 Java 21 Runtime**，核心工程思想确实吸收了业界头部框架的共识设计：
  * 类似 **`LangGraph` / `Spring AI Alibaba Graph`**：状态图 Checkpoint 持久化、HITL 中断与断点续跑（`WAITING_APPROVAL` → 恢复）；
  * 类似 **`AgentScope-Java`**：结构化消息流、可观测执行链路、分层记忆与 MCP 工具生态；
  * 类似字节 **`Eino`**：强调高并发慢 I/O 场景下的低抽象损耗与强类型编排（我们在 Java 里用 **JDK 21 Virtual Threads** 实现同等高并发吞吐）。
* **差异化亮点**：比起重型通用框架，OpsPilot 把 **企业级后端治理（52 工具 Hybrid Tool RAG、SQL CAS + Redis Lua 锁防重、Redis Stream `Last-Event-ID` 补发、1536d `pgvector` 记忆冲突消解、Docker 预热池、30 用例对比评测）** 全部做成了可直接跑通验证的端到端工程。

### 2. 项目里你遇到过最难排查的一个 Bug 是什么？（杀手锏真实故事！）
* **场景**：跑 30 用例真实 PostgreSQL + Redis Benchmark 时，发现通过率只有 **33.3%（10/30）**，耗时高达 **210.6s**，但单独查那 10 条成功用例，每条只有 **383~479ms** 且结果满分。
* **排查**：查 `eval_runs.summary_json` 发现 20 条失败用例的 `totalTokens` **分毫不差都是 `3242`**，`latencyMs` 全是 **~10.3s** —— 恰好卡在等待人工审批前的那一步触发了 10s 超时！
* **根因**：`AgentOrchestrator` 里写了**竞态发布顺序**：先 `state.setStatus(WAITING_APPROVAL)`，再 `createApproval(...)` 和 `state.setPendingApproval(approval)`。评测器轮询看到 `WAITING_APPROVAL` 时 `pendingApproval` 还是 `null`，于是漏掉了审批！
* **修复**：严格遵循 **先准备并发布数据字段（`setPendingApproval`），最后再原子切换状态标志（`setStatus(WAITING_APPROVAL)`）**。重跑后总耗时从 **210.6s → 11.2s**，通过率从 **33.3% → 100%**。

### 3. `docker-java` 在 Windows 上踩了什么坑？怎么解决的？
* `docker-java-transport-httpclient5` 不支持 Windows `npipe:////./pipe/dockerDesktopLinuxEngine`，会错误回退连接 `localhost:2375` 导致 `Connection refused`。通过将其切换为复用本机 Docker CLI 上下文的预热池管理（`--pull=never --network none --memory 128m --cpus 0.50 --pids-limit 64`），零新依赖实现了 `191~216ms` 的隔离执行与退出零残留。

### 4. 为什么挂载 52 个工具要上 Hybrid Tool RAG？只用向量检索不行吗？
* 运维工具名和报错术语包含大量精确标识符（如 `429`、`HikariCP`、`v2.4.1`、`query_slow_sql`），纯向量检索容易漏掉精确字面匹配；纯 BM25 又容易漏掉中英文同义表达（如“连接池耗尽” ↔ `hikari`）。因此采用 **BM25 + 1536 维语义向量 + RRF（Reciprocal Rank Fusion）** 双路融合，将 Schema Token 压缩 **`77.7%`**，精确率提升 **6.2×**，召回率达到 **`95.83%`**。

### 5. 高危写操作怎么保证“绝对不重复执行”？（三道防线）
1. **审批层**：`approval_requests` 表使用 **SQL CAS**（`UPDATE ... SET status = ? WHERE approval_id = ? AND status = 'PENDING'`），并发重复审批直接返回 `409 Conflict`；
2. **并发锁层**：Redis `SET NX EX` + **Lua 原子 compare-and-delete** 释放，防误删其他线程锁；
3. **幂等结果层**：以 `runId:toolName:sha256(canonicalArgs)` 为幂等键缓存执行结果，重试/重放直接命中缓存而不二次回滚。

### 6. 客户端弱网断线重连怎么保证 SSE 不丢事件？
* 每个事件由 Redis `INCR opspilot:seq:{runId}` 分配单调递增序号，序列化后 `XADD` 写入 `opspilot:stream:{runId}`（裁剪 500 条 + 24h TTL）。前端重连携带 `Last-Event-ID`，服务端从 Redis Stream 过滤出 `sequence > afterSeq` 的所有丢失事件增量补发。

### 7. 为什么用 JDK 21 虚拟线程？需要注意什么坑？
* Agent 调用 LLM、查 DB/Redis、等工具响应属于典型**高并发慢 I/O 场景**。虚拟线程将阻塞挂起从操作系统线程卸载到载体线程，避免传统 Tomcat/业务线程池被打满。需要注意避免在 `synchronized` 块内执行长时间 I/O（防 Carrier Thread Pinning），优先用 `ReentrantLock` / 原子操作。

### 8. 长期记忆中“新旧事实冲突”怎么处理？
* 普通 RAG 会把旧事实（“连接池上限 50”）和新事实（“扩容至 120”）同时召回，导致大模型输出矛盾结论。我们在写入新记忆时按 `(serviceName, memoryType)` 检索高相似或同标题的旧活跃记录，自动执行 **`is_active = false, superseded_by = newId`** 软淘汰，检索只查询 `is_active = TRUE` 的最新事实。

### 9. 如果接入真实大模型出现幻觉、乱输出 JSON 或死循环怎么办？
* `SpringAiLlmClient` 内置代码块剥离与 JSON 容错降级；`AgentOrchestrator` 配置了 `maxSteps`、`maxTotalTokens`（Token 预算上限熔断）、`seenCalls` 重复签名检测（死循环熔断）、`maxConsecutiveToolFailures`（连续工具失败熔断）与 `maxLlmRetries`（瞬时异常退避重试）。

### 10. 线上如果改了 Prompt 或换了模型，怎么判断变好了还是变差了？
* 通过 **Record & Replay** 将线上 Badcase 轨迹与工具输出固化下来零副作用离线回放；并通过 `POST /api/eval/benchmark` 跑 30 条覆盖 5 大故障域的基准评测集，自动量化对比 `passRate`、`toolPrecision`、`toolRecall`、`avgTokens`、`avgLatencyMs` 和 `guardrailCompliancePct`，结果落库 `eval_runs` 可回溯。
