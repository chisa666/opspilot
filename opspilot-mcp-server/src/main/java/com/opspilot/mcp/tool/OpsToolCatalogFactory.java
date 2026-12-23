package com.opspilot.mcp.tool;

import com.opspilot.common.model.IncidentScenario;
import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.common.model.ToolExecutionResult;
import com.opspilot.common.model.ToolRiskLevel;
import com.opspilot.mcp.scenario.SimulatedIncidentStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;

/**
 * Builds the 52-tool enterprise operations catalog across 8 domains (9 logical groups):
 * Monitoring (8), Logging & Tracing (7), Database (6), Cache & MQ (6),
 * Kubernetes & Runtime (6), Change & Config Mgmt (5), Incident Collab (2 READ + 6 LOW_RISK_WRITE),
 * Remediation (6 HIGH_RISK_WRITE).
 */
final class OpsToolCatalogFactory {

    private OpsToolCatalogFactory() {
    }

    static List<OpsTool> createAll(SimulatedIncidentStore incidentStore) {
        List<OpsTool> list = new ArrayList<>(56);
        addMonitoringTools(list, incidentStore);       // 8
        addLoggingTracingTools(list, incidentStore);   // 7
        addDatabaseTools(list, incidentStore);         // 6
        addCacheAndMqTools(list, incidentStore);       // 6
        addKubernetesTools(list, incidentStore);       // 6
        addChangeConfigTools(list, incidentStore);     // 5
        addCollabTools(list, incidentStore);           // 8 (2 read + 6 low-risk write)
        addRemediationTools(list);                     // 6 (high-risk write)
        return list; // Total = 52
    }

    private static void addMonitoringTools(List<OpsTool> list, SimulatedIncidentStore store) {
        list.add(tool(
                "query_metrics", "monitoring",
                "查询微服务实时监控指标（P99延迟、错误率、CPU、JVM堆、连接池、QPS）",
                ToolRiskLevel.READ_ONLY,
                Map.of("incidentId", "string", "service", "string"),
                List.of("metrics", "p99", "latency", "error", "cpu", "qps", "monitoring", "pool", "延迟", "指标"),
                (id, args) -> resolve(store, args)
                        .map(s -> ToolExecutionResult.ok(id, "query_metrics",
                                "已获取 " + s.serviceName() + " 实时监控指标", s.metrics(), 42))
                        .orElseGet(() -> ToolExecutionResult.fail(id, "query_metrics", "未找到对应故障场景指标", 15))
        ));
        list.add(simReadTool(store, "query_jvm_gc_stats", "monitoring",
                "查询服务 JVM Full GC / Young GC 频率、停顿耗时与老年代占比",
                List.of("jvm", "gc", "fullgc", "g1", "pause", "oom", "memory", "堆内存", "垃圾回收"),
                s -> Map.of("service", s.serviceName(), "gcCollector", "G1GC",
                        "fullGcPerMin", s.metrics().getOrDefault("full_gc_per_min", 0),
                        "heapUsedPct", s.metrics().getOrDefault("jvm_heap_used_pct", 54.2),
                        "youngGcAvgMs", 28)));
        list.add(simReadTool(store, "query_thread_pool_stats", "monitoring",
                "查询 Tomcat / 业务线程池活跃线程数、队列堆积与拒绝策略触发次数",
                List.of("thread", "pool", "tomcat", "busy", "queue", "blocked", "线程池", "阻塞"),
                s -> Map.of("service", s.serviceName(),
                        "busyThreads", s.metrics().getOrDefault("tomcat_busy_threads", 48),
                        "maxThreads", s.metrics().getOrDefault("tomcat_max_threads", 200),
                        "queueSize", s.metrics().getOrDefault("db_pool_pending", 0))));
        list.add(simReadTool(store, "query_cpu_profile", "monitoring",
                "抓取微服务 CPU 火焰图热点方法 Top-5 占比",
                List.of("cpu", "flamegraph", "profile", "hotspot", "usage", "火焰图", "高负载"),
                s -> Map.of("service", s.serviceName(),
                        "cpuPct", s.metrics().getOrDefault("cpu_usage_pct", 42.5),
                        "topMethods", List.of("com.opspilot.Handler.process (34%)", "org.apache.http.io.read (21%)"))));
        list.add(simReadTool(store, "query_memory_heap_histogram", "monitoring",
                "查询 JVM 堆对象直方图，定位疑似内存泄漏的大对象类",
                List.of("heap", "histogram", "leak", "retained", "oom", "class", "内存泄漏", "对象"),
                s -> Map.of("service", s.serviceName(),
                        "heapUsedPct", s.metrics().getOrDefault("jvm_heap_used_pct", 58.0),
                        "topRetainedClass", s.metrics().getOrDefault("retained_class", "java.lang.String"))));
        list.add(simReadTool(store, "query_network_io", "monitoring",
                "查询容器/节点网卡出入流量、TCP 重传率与连接 TIME_WAIT 数量",
                List.of("network", "io", "tcp", "retransmit", "bandwidth", "socket", "网络", "丢包"),
                s -> Map.of("service", s.serviceName(), "rxMbps", 312.4, "txMbps", 289.1, "tcpRetransmitPct", 0.04)));
        list.add(simReadTool(store, "query_sla_burn_rate", "monitoring",
                "查询服务 SLO/SLA 错误预算消耗速率与可用性达标状态",
                List.of("sla", "slo", "error-budget", "burn-rate", "availability", "可用性"),
                s -> Map.of("service", s.serviceName(), "targetSlo", "99.95%",
                        "currentAvailability", "99.12%", "burnRate1h", 17.6)));
        list.add(simReadTool(store, "list_active_alerts", "monitoring",
                "列出当前活跃的 Prometheus / Alertmanager 告警事件",
                List.of("alert", "prometheus", "firing", "p1", "p2", "告警", "通知"),
                s -> Map.of("service", s.serviceName(), "severity", s.severity(),
                        "firingCount", 3, "primaryAlert", s.title())));
    }

    private static void addLoggingTracingTools(List<OpsTool> list, SimulatedIncidentStore store) {
        list.add(tool(
                "query_error_logs", "logging",
                "检索微服务最近的 ERROR/WARN 报错日志与异常堆栈片段",
                ToolRiskLevel.READ_ONLY,
                Map.of("incidentId", "string", "service", "string"),
                List.of("logs", "error", "stacktrace", "exception", "timeout", "oom", "日志", "报错", "异常"),
                (id, args) -> resolve(store, args)
                        .map(s -> ToolExecutionResult.ok(id, "query_error_logs",
                                "命中 " + s.errorLogs().size() + " 条关键异常日志",
                                Map.of("service", s.serviceName(), "logs", s.errorLogs()), 58))
                        .orElseGet(() -> ToolExecutionResult.fail(id, "query_error_logs", "未找到对应异常日志", 12))
        ));
        list.add(simReadTool(store, "query_warn_logs", "logging",
                "检索微服务最近 WARN 级别警告日志（慢查询、重试、限流等）",
                List.of("warn", "logs", "retry", "slow", "throttle", "警告日志"),
                s -> Map.of("service", s.serviceName(), "warnCount15m", 412, "sample", s.errorLogs())));
        list.add(simReadTool(store, "query_access_logs", "logging",
                "查询网关或服务的 HTTP 访问日志分布（状态码 2xx/4xx/5xx、Top URI）",
                List.of("access", "http", "429", "500", "502", "504", "nginx", "访问日志", "状态码"),
                s -> Map.of("service", s.serviceName(),
                        "http500RatePct", s.metrics().getOrDefault("error_rate_pct", 0.5),
                        "http429RatePct", s.metrics().getOrDefault("http_429_rate_pct", 0.0))));
        list.add(simReadTool(store, "query_trace_waterfall", "tracing",
                "获取指定接口慢请求的分布式链路 Trace 瀑布图耗时分解",
                List.of("trace", "span", "waterfall", "jaeger", "otel", "latency", "链路追踪"),
                s -> Map.of("service", s.serviceName(), "p99Ms", s.metrics().getOrDefault("p99_latency_ms", 200),
                        "slowestSpan", "downstream-or-db-call")));
        list.add(simReadTool(store, "query_downstream_dependencies", "tracing",
                "查询服务拓扑下游依赖的健康度、P99 延迟、超时与熔断器状态",
                List.of("downstream", "dependency", "topology", "circuit-breaker", "risk-engine", "下游", "依赖", "级联"),
                s -> Map.of("service", s.serviceName(),
                        "downstream", s.metrics().getOrDefault("downstream_service", "mysql-primary"),
                        "downstreamP99Ms", s.metrics().getOrDefault("downstream_p99_ms", 42),
                        "circuitBreakerState", s.metrics().getOrDefault("circuit_breaker_state", "CLOSED"))));
        list.add(simReadTool(store, "search_exception_fingerprint", "logging",
                "按异常指纹聚合最近 1 小时报错分布及首次出现版本",
                List.of("fingerprint", "exception", "stacktrace", "regression", "异常聚合"),
                s -> Map.of("service", s.serviceName(), "firstSeenVersion",
                        s.deployments().isEmpty() ? "unknown" : s.deployments().get(0).get("version"),
                        "occurrences1h", 1984)));
        list.add(simReadTool(store, "query_audit_logs", "logging",
                "查询平台配置修改、权限变更与运维手工操作审计日志",
                List.of("audit", "config", "operator", "manual", "审计日志", "变更操作"),
                s -> Map.of("service", s.serviceName(), "recentChanges", s.deployments())));
    }

    private static void addDatabaseTools(List<OpsTool> list, SimulatedIncidentStore store) {
        list.add(tool(
                "query_slow_sql", "database",
                "查询 MySQL 慢 SQL 执行摘要、平均耗时、扫描行数与索引命中情况",
                ToolRiskLevel.READ_ONLY,
                Map.of("incidentId", "string", "service", "string"),
                List.of("sql", "slow", "mysql", "database", "index", "full-table-scan", "慢SQL", "数据库", "索引"),
                (id, args) -> resolve(store, args)
                        .map(s -> ToolExecutionResult.ok(id, "query_slow_sql",
                                s.slowSqls().isEmpty() ? "未检测到明显慢 SQL" : "发现 " + s.slowSqls().size() + " 条高耗时慢 SQL",
                                Map.of("service", s.serviceName(), "slowSqls", s.slowSqls()), 64))
                        .orElseGet(() -> ToolExecutionResult.fail(id, "query_slow_sql", "未找到对应慢 SQL 数据", 10))
        ));
        list.add(simReadTool(store, "query_db_connection_pool", "database",
                "查询 HikariCP / Druid 数据库连接池活跃数、最大连接数与等待线程数",
                List.of("hikari", "druid", "db", "pool", "connection", "timeout", "连接池", "数据库连接"),
                s -> Map.of("service", s.serviceName(),
                        "active", s.metrics().getOrDefault("db_pool_active", 12),
                        "max", s.metrics().getOrDefault("db_pool_max", 50),
                        "pending", s.metrics().getOrDefault("db_pool_pending", 0))));
        list.add(simReadTool(store, "query_db_lock_waits", "database",
                "查询 MySQL InnoDB 行锁等待、死锁记录与阻塞事务",
                List.of("lock", "deadlock", "innodb", "transaction", "blocking", "死锁", "锁等待"),
                s -> Map.of("service", s.serviceName(), "lockWaits", 0, "deadlocksLast1h", 0)));
        list.add(simReadTool(store, "explain_sql_plan", "database",
                "对指定 SQL 执行 EXPLAIN 执行计划分析，检查全表扫描和 filesort",
                List.of("explain", "plan", "scan", "filesort", "index", "执行计划"),
                s -> Map.of("service", s.serviceName(),
                        "plan", s.slowSqls().isEmpty() ? "using index" : "type=ALL, extra=Using filesort")));
        list.add(simReadTool(store, "query_table_indexes", "database",
                "查看业务表的现有索引列表与区分度统计",
                List.of("index", "schema", "table", "cardinality", "索引", "联合索引"),
                s -> Map.of("service", s.serviceName(), "indexes", List.of("PRIMARY(id)", "idx_user_id(user_id)"))));
        list.add(simReadTool(store, "query_replication_lag", "database",
                "查询 MySQL 主从复制延迟（Seconds_Behind_Master）",
                List.of("replication", "lag", "slave", "replica", "mysql", "主从延迟"),
                s -> Map.of("service", s.serviceName(), "secondsBehindMaster", 0)));
    }

    private static void addCacheAndMqTools(List<OpsTool> list, SimulatedIncidentStore store) {
        list.add(simReadTool(store, "query_redis_hotkeys", "cache-mq",
                "扫描 Redis 集群热键（HotKey）与大键（BigKey）分布及单分片 QPS",
                List.of("redis", "hotkey", "bigkey", "hotspot", "cache", "热键", "缓存击穿"),
                s -> Map.of("service", s.serviceName(),
                        "hotkey", s.metrics().getOrDefault("redis_hotkey", "none"),
                        "hotkeyQps", s.metrics().getOrDefault("redis_hotkey_qps", 0),
                        "redisCpuPct", s.metrics().getOrDefault("redis_cpu_pct", 18.0))));
        list.add(simReadTool(store, "query_redis_slowlog", "cache-mq",
                "获取 Redis SLOWLOG 慢命令记录（如 KEYS / SMEMBERS / 大对象读写）",
                List.of("redis", "slowlog", "latency", "command", "慢命令"),
                s -> Map.of("service", s.serviceName(), "slowCommands", List.of())));
        list.add(simReadTool(store, "query_redis_memory_stats", "cache-mq",
                "查询 Redis 内存使用率、碎片率、淘汰 key 数量与连接数",
                List.of("redis", "memory", "eviction", "fragmentation", "缓存内存"),
                s -> Map.of("service", s.serviceName(), "memoryUsedPct", 62.4, "evictedKeysPerMin", 12)));
        list.add(simReadTool(store, "query_mq_consumer_lag", "cache-mq",
                "查询 RocketMQ / Kafka 消费者组消息堆积量与消费 TPS",
                List.of("mq", "kafka", "rocketmq", "lag", "consumer", "消息堆积"),
                s -> Map.of("service", s.serviceName(), "consumerLag", 140, "consumeTps", 1820)));
        list.add(simReadTool(store, "query_mq_dead_letter_queue", "cache-mq",
                "检查消息队列死信队列（DLQ）异常消息数量与样例",
                List.of("dlq", "dead-letter", "mq", "poison-message", "死信队列"),
                s -> Map.of("service", s.serviceName(), "dlqCount", 0)));
        list.add(simReadTool(store, "query_cache_hit_ratio", "cache-mq",
                "查询本地缓存与 Redis 二级缓存命中率及回源穿透 QPS",
                List.of("cache", "hit-ratio", "miss", "breakdown", "穿透", "击穿", "命中率"),
                s -> Map.of("service", s.serviceName(),
                        "hitRatioPct", s.metrics().getOrDefault("cache_hit_rate_pct", 97.4))));
    }

    private static void addKubernetesTools(List<OpsTool> list, SimulatedIncidentStore store) {
        list.add(simReadTool(store, "list_k8s_pods", "kubernetes",
                "列出微服务在 Kubernetes 集群中的所有 Pod 状态、IP 与所在节点",
                List.of("k8s", "kubernetes", "pod", "status", "ready", "容器"),
                s -> Map.of("service", s.serviceName(), "replicasReady", "4/4", "namespace", "prod")));
        list.add(simReadTool(store, "query_pod_events", "kubernetes",
                "查询 K8s Pod 最近调度、健康检查失败（Probe）与 OOMKilled 事件",
                List.of("k8s", "event", "probe", "oomkilled", "evict", "调度"),
                s -> Map.of("service", s.serviceName(), "warningEvents", List.of())));
        list.add(simReadTool(store, "query_pod_restarts", "kubernetes",
                "统计近 15 分钟 Pod 重启次数与退出码（如 ExitCode 137 OOM）",
                List.of("pod", "restart", "crashloop", "137", "oom", "重启"),
                s -> Map.of("service", s.serviceName(),
                        "restarts15m", s.metrics().getOrDefault("pod_restarts_15m", 0))));
        list.add(simReadTool(store, "query_node_resource_pressure", "kubernetes",
                "查询 K8s 宿主机节点 CPU/内存/磁盘 IO 压力与驱逐状态",
                List.of("node", "disk", "inode", "memory-pressure", "宿主机"),
                s -> Map.of("service", s.serviceName(), "nodePressure", "NORMAL")));
        list.add(simReadTool(store, "query_ingress_status", "kubernetes",
                "查询 Ingress / API 网关路由规则、TLS 证书与上游健康检查状态",
                List.of("ingress", "gateway", "route", "502", "upstream", "网关"),
                s -> Map.of("service", s.serviceName(), "ingressHealthy", true)));
        list.add(simReadTool(store, "query_hpa_status", "kubernetes",
                "查看 HPA 自动扩缩容当前副本数、目标阈值与最大副本上限",
                List.of("hpa", "autoscale", "replicas", "scale", "扩缩容"),
                s -> Map.of("service", s.serviceName(), "currentReplicas", 4, "minReplicas", 2, "maxReplicas", 16)));
    }

    private static void addChangeConfigTools(List<OpsTool> list, SimulatedIncidentStore store) {
        list.add(tool(
                "list_deployments", "change-mgmt",
                "查询微服务最近的发布版本、上线时间、发布人与变更摘要",
                ToolRiskLevel.READ_ONLY,
                Map.of("incidentId", "string", "service", "string"),
                List.of("deploy", "release", "version", "change", "rollback", "发布", "变更", "版本"),
                (id, args) -> resolve(store, args)
                        .map(s -> ToolExecutionResult.ok(id, "list_deployments",
                                "查询到最近 " + s.deployments().size() + " 条发布/变更记录",
                                Map.of("service", s.serviceName(), "deployments", s.deployments()), 36))
                        .orElseGet(() -> ToolExecutionResult.fail(id, "list_deployments", "未找到对应发布记录", 10))
        ));
        list.add(simReadTool(store, "diff_release_commits", "change-mgmt",
                "对比当前线上版本与上一稳定版本的 Git 提交记录与 SQL/配置差异",
                List.of("diff", "git", "commit", "release", "code-change", "代码变更"),
                s -> Map.of("service", s.serviceName(), "deployments", s.deployments())));
        list.add(simReadTool(store, "query_config_changes", "change-mgmt",
                "查询 Nacos / Apollo 配置中心最近 24 小时推送变更记录",
                List.of("config", "nacos", "apollo", "limit", "threshold", "配置变更", "误配"),
                s -> Map.of("service", s.serviceName(), "recentConfigChanges", s.deployments())));
        list.add(simReadTool(store, "query_feature_flags", "change-mgmt",
                "查询微服务灰度开关与 Feature Flag 当前生效状态",
                List.of("feature-flag", "toggle", "gray", "canary", "灰度开关"),
                s -> Map.of("service", s.serviceName(), "flags", Map.of("newQueryPath", true))));
        list.add(simReadTool(store, "query_rate_limit_rules", "change-mgmt",
                "查询 Sentinel / 网关当前生效的限流 QPS 规则与熔断阈值",
                List.of("rate-limit", "sentinel", "429", "qps", "throttle", "限流", "阈值"),
                s -> Map.of("service", s.serviceName(),
                        "configuredLimit", s.metrics().getOrDefault("configured_global_qps_limit", 30000),
                        "expectedLimit", s.metrics().getOrDefault("expected_global_qps_limit", 30000))));
    }

    private static void addCollabTools(List<OpsTool> list, SimulatedIncidentStore store) {
        list.add(simReadTool(store, "query_oncall_schedule", "collab",
                "查询当前时段负责该微服务的值班工程师（On-Call）与升级联系人",
                List.of("oncall", "owner", "escalation", "值班人", "联系人"),
                s -> Map.of("service", s.serviceName(), "primaryOncall", "sre-alice", "backup", "dev-bob")));
        list.add(simReadTool(store, "search_runbook_wiki", "collab",
                "检索内部 SRE Runbook 应急预案与历史故障处置文档",
                List.of("runbook", "wiki", "sop", "playbook", "预案", "手册"),
                s -> Map.of("service", s.serviceName(), "runbookUrl", "https://wiki.internal/runbook/" + s.serviceName())));

        list.add(lowRiskWriteTool("create_incident_ticket", "collab",
                "创建故障追踪工单并关联当前告警 ID",
                Map.of("service", "string", "title", "string", "severity", "string"),
                List.of("ticket", "jira", "incident", "create", "工单")));
        list.add(lowRiskWriteTool("post_oncall_slack_notice", "collab",
                "向值班群发送故障进展同步通知",
                Map.of("channel", "string", "message", "string"),
                List.of("slack", "im", "notify", "notice", "通知", "同步")));
        list.add(lowRiskWriteTool("add_incident_timeline_note", "collab",
                "向故障时间轴追加一条排障证据记录",
                Map.of("incidentId", "string", "note", "string"),
                List.of("timeline", "note", "comment", "时间轴")));
        list.add(lowRiskWriteTool("trigger_thread_dump_capture", "collab",
                "异步触发一次轻量级 JVM 线程栈快照（jstack）用于排障取证",
                Map.of("service", "string", "podName", "string"),
                List.of("jstack", "thread-dump", "capture", "snapshot", "线程栈")));
        list.add(lowRiskWriteTool("trigger_heap_dump_snapshot", "collab",
                "异步触发一次内存堆快照采样并上传对象存储（隔离执行）",
                Map.of("service", "string", "podName", "string"),
                List.of("jmap", "heap-dump", "oom", "snapshot", "堆快照")));
        list.add(lowRiskWriteTool("enable_debug_sampling", "collab",
                "临时开启 5 分钟 1% 低比例链路全量采样以收集慢请求证据",
                Map.of("service", "string", "durationMinutes", "integer"),
                List.of("sampling", "debug", "trace", "采样")));
    }

    private static void addRemediationTools(List<OpsTool> list) {
        list.add(tool(
                "rollback_release", "remediation",
                "【高危写操作】将指定微服务回滚至目标稳定版本（必须经过人工审批门禁与幂等锁）",
                ToolRiskLevel.HIGH_RISK_WRITE,
                Map.of("service", "string", "targetVersion", "string"),
                List.of("rollback", "release", "version", "remediation", "write", "high-risk", "回滚", "应急处置"),
                (id, args) -> {
                    String service = String.valueOf(args.get("service"));
                    String targetVersion = String.valueOf(args.get("targetVersion"));
                    return ToolExecutionResult.ok(id, "rollback_release",
                            "已安全回滚 " + service + " -> " + targetVersion + "（已通过人工审批与幂等锁校验）",
                            Map.of("service", service, "targetVersion", targetVersion, "status", "ROLLED_BACK_SIMULATED"),
                            120);
                }
        ));
        list.add(tool(
                "update_rate_limit", "remediation",
                "【高危写操作】动态调整服务或网关资源的限流 QPS 阈值（必须经过人工审批门禁）",
                ToolRiskLevel.HIGH_RISK_WRITE,
                Map.of("service", "string", "resource", "string", "qpsLimit", "integer"),
                List.of("rate-limit", "sentinel", "gateway", "429", "qps", "remediation", "high-risk", "限流", "调大"),
                (id, args) -> {
                    String service = String.valueOf(args.get("service"));
                    String resource = String.valueOf(args.get("resource"));
                    Object qpsLimit = args.get("qpsLimit");
                    return ToolExecutionResult.ok(id, "update_rate_limit",
                            "已更新限流阈值：" + service + "/" + resource + " -> " + qpsLimit + " QPS（已通过人工审批与幂等锁校验）",
                            Map.of("service", service, "resource", resource, "qpsLimit", qpsLimit, "status", "RATE_LIMIT_APPLIED_SIMULATED"),
                            95);
                }
        ));
        list.add(highRiskWriteTool("scale_replicas",
                "【高危写操作】调整 K8s Deployment 副本数以应对突发流量",
                Map.of("service", "string", "replicas", "integer"),
                List.of("scale", "replicas", "k8s", "hpa", "扩容", "缩容")));
        list.add(highRiskWriteTool("evict_cache_key",
                "【高危写操作】删除或刷新指定 Redis 缓存键（注意防击穿）",
                Map.of("service", "string", "cacheKey", "string"),
                List.of("redis", "evict", "delete", "cache", "缓存清理")));
        list.add(highRiskWriteTool("kill_slow_query",
                "【高危写操作】强制终止正在阻塞连接池的指定 MySQL 慢查询线程",
                Map.of("service", "string", "queryThreadId", "integer"),
                List.of("mysql", "kill", "slow-query", "sql", "终止查询")));
        list.add(highRiskWriteTool("toggle_circuit_breaker",
                "【高危写操作】强制打开或关闭下游依赖服务的熔断降级开关",
                Map.of("service", "string", "downstream", "string", "state", "string"),
                List.of("circuit-breaker", "fallback", "degrade", "熔断", "降级")));
    }

    private static OpsTool simReadTool(
            SimulatedIncidentStore store,
            String name,
            String category,
            String description,
            List<String> tags,
            java.util.function.Function<IncidentScenario, Map<String, Object>> extractor
    ) {
        return tool(
                name, category, description, ToolRiskLevel.READ_ONLY,
                Map.of("incidentId", "string", "service", "string"), tags,
                (id, args) -> resolve(store, args)
                        .map(s -> ToolExecutionResult.ok(id, name,
                                "已获取 " + s.serviceName() + " 的 " + name + " 诊断数据",
                                extractor.apply(s), 35))
                        .orElseGet(() -> ToolExecutionResult.ok(id, name,
                                "已查询 " + name + "（无特定场景异常数据）",
                                Map.of("status", "NO_ANOMALY"), 25))
        );
    }

    private static OpsTool lowRiskWriteTool(
            String name, String category, String description,
            Map<String, String> params, List<String> tags
    ) {
        return tool(name, category, description, ToolRiskLevel.LOW_RISK_WRITE, params, tags,
                (id, args) -> ToolExecutionResult.ok(id, name,
                        "低风险协同操作执行成功：" + name,
                        Map.of("tool", name, "arguments", args, "status", "SIMULATED_OK"), 45));
    }

    private static OpsTool highRiskWriteTool(
            String name, String description,
            Map<String, String> params, List<String> tags
    ) {
        return tool(name, "remediation", description, ToolRiskLevel.HIGH_RISK_WRITE, params, tags,
                (id, args) -> ToolExecutionResult.ok(id, name,
                        "高危处置动作模拟完成：" + name + "（已通过审批与幂等校验）",
                        Map.of("tool", name, "arguments", args, "status", "SIMULATED_APPLIED"), 110));
    }

    private static OpsTool tool(
            String name, String category, String description,
            ToolRiskLevel riskLevel, Map<String, String> parameters,
            List<String> tags, BiFunction<String, Map<String, Object>, ToolExecutionResult> handler
    ) {
        ToolDescriptor desc = new ToolDescriptor(name, category, description, riskLevel, parameters, tags);
        return new OpsTool() {
            @Override
            public ToolDescriptor descriptor() {
                return desc;
            }

            @Override
            public ToolExecutionResult execute(String callId, Map<String, Object> arguments) {
                return handler.apply(callId, arguments == null ? new LinkedHashMap<>() : arguments);
            }
        };
    }

    private static Optional<IncidentScenario> resolve(SimulatedIncidentStore store, Map<String, Object> args) {
        Object incidentId = args.get("incidentId");
        if (incidentId != null) {
            Optional<IncidentScenario> byId = store.findById(String.valueOf(incidentId));
            if (byId.isPresent()) {
                return byId;
            }
        }
        Object service = args.get("service");
        if (service != null) {
            return store.findByService(String.valueOf(service));
        }
        return Optional.empty();
    }
}
