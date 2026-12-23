# OpsPilot 全量开发路线图（5 个里程碑）

不为了赶时间刻意缩水，按生产级后端标准推进 5 个可独立演示、可测试验证的里程碑：

## Milestone 1：6 模块工程骨架与可运行垂直闭环
- [x] 创建 `f:\Project\opspilot` 多模块 Maven 工程（6 个子模块）
- [x] `docker-compose.yml`（复用本机已有 `pgvector/pgvector:pg17` 与 `redis/redis-stack:7.2.0-v18`，`pull_policy: never` 零下载）与 PostgreSQL Schema (`init.sql`)
- [x] `opspilot-common` 核心领域模型与 SSE `AgentEvent` 协议
- [x] `opspilot-mcp-server` 5 个真实微服务故障场景（慢 SQL / Redis 热键 / OOM / 级联超时 / 限流配置错误）与 6 个基础运维工具
- [x] `opspilot-sandbox` 沙箱执行器抽象与 `LocalMockSandboxExecutor`
- [x] `opspilot-core` 可插拔 `LlmClient`（零 Key `SimulatedLlmClient` + Spring AI OpenAI 兼容 `SpringAiLlmClient`）、JDK 21 虚拟线程 `AgentOrchestrator`、支持 `Last-Event-ID` 的 `SseEventHub`
- [x] `opspilot-app` REST/SSE API + 暗色系交互式 Web Console (`static/index.html`)
- [x] `mvn clean test` 端到端验证通过

## Milestone 2：标准 MCP Server (52 工具) + Hybrid Tool RAG + 高危写操作护栏
- [x] 直接复用本机统一中间件容器 `postgres`（`pgvector/pgvector:pg17`，独立 `opspilot` 库）与 `redis`（`redis/redis-stack:7.2.0-v18`），不创建重复容器与卷
- [x] 将 `opspilot-mcp-server` 扩展至 **52 个企业级运维工具**（监控/日志链路/数据库/缓存MQ/K8s/变更配置/协同/高危处置）并增加 Spring AI `@Tool` MCP Server 桥接
- [x] 在 `opspilot-core` 实现 **Hybrid Tool RAG Router**（BM25 关键词 + 向量语义混合检索 + RRF 融合 + 动态 Top-K 注入与 Token 节省统计）
- [x] 落地写操作护栏：参数 Schema 强校验 + **Redis 分布式锁（Lua 原子释放）+ 幂等键防重** + `HIGH_RISK_WRITE` 自动触发 HITL 人工审批挂起/恢复（防重复提交 `409 Conflict`）
- [x] 升级 REST API 与 Web Console（Tool RAG 统计条、52 工具搜索过滤、交互式高危审批按钮）

## Milestone 3：持久化 StateGraph Checkpoint + 容错熔断 + Redis Stream 断线续传
- [x] H2 (`schema-h2.sql`) + PostgreSQL 17 (`JSONB`) 双模式 JDBC 持久化 `RunStateRepository`（`agent_runs`、`graph_checkpoints`、`approval_requests`）
- [x] 审批单 **SQL CAS 原子状态流转**防跨实例重复审批；每次节点流转落库完整 `GraphState` 快照，支持模拟宕机/清空内存后精确恢复执行
- [x] 实现死循环检测、Token 预算上限熔断、连续工具失败熔断、LLM 瞬时异常自动重试（`AgentGuardrailProperties` 可配置）
- [x] 将事件存储升级为 **`RedisStreamEventStore`**（`opspilot:stream:*`），并在真实 `postgres` + `redis` 统一容器上完成端到端联调与 `Last-Event-ID` 补发验证

## Milestone 4：分层记忆 + Context 压缩 + Docker 沙箱预热池
- [x] 将语义嵌入升级至 **1536 维**（直接对齐 PostgreSQL `vector(1536)` HNSW 索引列）
- [x] 实现 **`ContextCompressor`**：超长日志去重压缩（保留 ERROR/WARN/SQL 高信噪比行）+ 滑动窗口与滚动摘要（稳定 LLM KV-Cache 前缀）
- [x] 实现 **`LayeredMemoryService`** + `pgvector` HNSW 余弦检索（H2 本地回退）+ **新旧事实冲突消解**（自动将旧记录置为 `is_active=false` 并关联 `superseded_by`）
- [x] 实现 **`DockerWarmPoolSandboxExecutor`**（复用本机 `eclipse-temurin:17-jre`，`--pull=never --network none --memory 128m --cpus 0.50 --pids-limit 64`，实测预热池执行耗时 **191~216ms**，高危命令 0ms 拦截，退出零残留）

## Milestone 5：OpenTelemetry + Record/Replay + 自动化评测与压测报告
- [ ] 接入 Micrometer + OpenTelemetry + Jaeger，记录 `Trace -> Span(LLM/Tool/Memory/Guardrail)` 耗时、TTFT、Token 与成本归因
- [ ] 在 `opspilot-eval` 实现工具输出录制回放（Record & Replay）
- [ ] 构建 **30~50 条评测用例集**，自动输出“全量工具 vs Tool RAG”、“无记忆 vs 历史记忆”、“写操作安全拦截率”量化对比报告
- [ ] 提供 k6 / JMeter 高并发 SSE 压测脚本与简历/面试数据汇总文档
