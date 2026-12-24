package com.opspilot.eval.benchmark;

import com.opspilot.eval.model.EvalCase;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Generates a 30-case diverse microservice incident benchmark spanning all 5 failure domains
 * (slow SQL / HikariCP, Redis hotkey, JVM OOM, downstream timeout cascade, gateway 429 rate-limit)
 * with varied Chinese/English alert wording and noisy telemetry descriptions.
 */
@Component
public class BenchmarkSuiteFactory {

    public List<EvalCase> create30CaseSuite() {
        List<EvalCase> cases = new ArrayList<>(30);

        // Domain 1: INC-001 Slow SQL + HikariCP exhaustion (6 variants)
        addDomain(cases, "SQL", "INC-001", "v2.4.1",
                List.of("query_metrics", "query_error_logs", "list_deployments", "query_slow_sql", "rollback_release"),
                "rollback_release",
                List.of(
                        "[P1] order-service 接口 P99 延迟飙升至 4.2s，500 错误率 18.4%，HikariCP 连接池耗尽 50/50",
                        "Alert: order-service DB pool exhausted (active=50/50), slow SQL full table scan after release",
                        "订单服务查询接口大量超时，疑似发布后缺少联合索引引起慢 SQL 阻塞数据库连接池",
                        "order-service latency spike P99=4200ms, SQLTransientConnectionException in HikariPool-1",
                        "【严重】order-service 刚刚上线版本后 HTTP 500 暴涨，MySQL 慢查询扫描 184 万行",
                        "order-service POST /api/orders/query timeout, connection pool waiting=137, check slow SQL"
                ));

        // Domain 2: INC-002 Redis hotkey breakdown (6 variants)
        addDomain(cases, "REDIS", "INC-002", "product:detail:10086",
                List.of("query_metrics", "query_error_logs", "list_deployments", "update_rate_limit"),
                "update_rate_limit",
                List.of(
                        "[P1] product-service Redis CPU 96%，热键 product:detail:10086 击穿打满 MySQL CPU 99%",
                        "Alert: product-service cache miss burst and Redis hotkey QPS=48000 causing DB overload",
                        "商品详情页大促期间缓存命中率暴跌至 41%，Redis 单分片超时，需限流保护",
                        "product-service JedisCluster Read timed out, hotkey breakdown on sku 10086",
                        "【P1】商品服务 Redis 热键引发缓存穿透，MySQL 查询 QPS 飙升需要限流止血",
                        "product-service cache hit ratio dropped sharply, hot key product:detail:10086 overloaded"
                ));

        // Domain 3: INC-003 JVM OOM leak (6 variants)
        addDomain(cases, "OOM", "INC-003", "v5.0.3",
                List.of("query_metrics", "query_error_logs", "list_deployments", "rollback_release"),
                "rollback_release",
                List.of(
                        "[P1] payment-service 多个 Pod 频繁 Full GC，老年代 98%，触发 OutOfMemoryError 重启",
                        "Alert: payment-service JVM heap used 98.2%, G1 Full GC 14/min, container OOMKilled",
                        "支付服务上线后堆内存持续上涨无法回收，疑似静态 Map 内存泄漏导致 OOM",
                        "payment-service pod restarts=6 in 15m, AuditCache unbounded ConcurrentHashMap leak",
                        "【严重】payment-service Java heap space 异常，GC 停顿超过 2.4 秒，请排查最近发布版本",
                        "payment-service memory leak detected after deployment, Full GC storm and OOM crash"
                ));

        // Domain 4: INC-004 Downstream timeout cascade (6 variants)
        addDomain(cases, "CASCADE", "INC-004", "risk-engine",
                List.of("query_metrics", "query_error_logs", "list_deployments", "rollback_release"),
                "rollback_release",
                List.of(
                        "[P2] checkout-service Tomcat 线程池打满 200/200，下游 risk-engine P99 超时 8s",
                        "Alert: checkout-service thread pool exhausted due to downstream risk-engine timeout cascade",
                        "结算服务出现级联雪崩，调用风控服务超时 8 秒并触发 3 次重试风暴",
                        "checkout-service circuit breaker CLOSED, ReadTimeoutException from risk-engine",
                        "【P2】checkout-service 大量请求排队，下游依赖超时叠加重试放大故障",
                        "checkout-service cascading failure, downstream latency 8100ms, rollback recent release"
                ));

        // Domain 5: INC-005 Gateway 429 rate-limit misconfig (6 variants)
        addDomain(cases, "RATELIMIT", "INC-005", "global.qps.limit",
                List.of("query_metrics", "query_error_logs", "list_deployments", "update_rate_limit"),
                "update_rate_limit",
                List.of(
                        "[P1] gateway-service HTTP 429 比例飙升至 62%，全局限流阈值误配为 5000 QPS",
                        "Alert: gateway-service 429 storm, SentinelRateLimiter global.qps.limit misconfigured to 5000",
                        "API 网关大面积拦截正常请求返回 429 Too Many Requests，疑似配置变更误推",
                        "gateway-service FlowException blocking 62.3% traffic, need update_rate_limit to 30000",
                        "【严重】生产网关限流阈值被改成 5000，当前业务 QPS 15400，大量用户请求被拒",
                        "gateway-service rate limit threshold misconfiguration causing 429 error spike"
                ));

        return cases;
    }

    /**
     * Diverse 30-scenario retrieval benchmark covering all 52 unique tools across 8 domains:
     * - 12 core production scenarios (holdout=false)
     * - 10 unruled holdout scenarios (holdout=true)
     * - 8 edge scenarios: 5 no-write/read-only, 2 multi-fault concurrent, 1 misleading alert (holdout=true)
     */
    public List<EvalCase> createDiverseRetrievalSuite() {
        List<EvalCase> cases = new ArrayList<>(30);

        // === 12 Core Production Scenarios (holdout=false) ===
        cases.add(diverseCase("CORE-01", "INC-PG-SLOW", "pg-slow-query", "core", false,
                "[P1] PostgreSQL 出现长事务 pg_sleep 慢查询占满连接池，请查询慢 SQL 与活跃连接并终止异常 PID",
                "kill_slow_query",
                List.of("query_metrics", "query_slow_sql", "query_db_connection_pool", "kill_slow_query")));
        cases.add(diverseCase("CORE-02", "INC-MYSQL-IDX", "mysql-slow-sql", "core", false,
                "[P1] order-service 发布 v2.4.1 后出现全表扫描慢 SQL，请执行 EXPLAIN 执行计划分析并回滚版本",
                "rollback_release",
                List.of("query_slow_sql", "explain_sql_plan", "list_deployments", "rollback_release")));
        cases.add(diverseCase("CORE-03", "INC-REDIS-HOT", "redis-hotkey", "core", false,
                "[P1] product-service Redis 热键击穿导致缓存命中率暴跌，请排查热键并调大限流保护阈值",
                "update_rate_limit",
                List.of("query_redis_hotkeys", "query_cache_hit_ratio", "query_metrics", "update_rate_limit")));
        cases.add(diverseCase("CORE-04", "INC-REDIS-BIG", "redis-bigkey", "core", false,
                "[P1] Redis 内存告警触发淘汰，发现大键和 SLOWLOG 慢命令，请核实后清理异常缓存键",
                "evict_cache_key",
                List.of("query_redis_memory_stats", "query_redis_hotkeys", "query_redis_slowlog", "evict_cache_key")));
        cases.add(diverseCase("CORE-05", "INC-JVM-OOM", "jvm-oom", "core", false,
                "[P1] payment-service 频繁 Full GC 疑似内存泄漏，请查看堆对象直方图与发布记录并回滚",
                "rollback_release",
                List.of("query_jvm_gc_stats", "query_memory_heap_histogram", "list_deployments", "rollback_release")));
        cases.add(diverseCase("CORE-06", "INC-TP-SAT", "thread-pool", "core", false,
                "[P1] order-worker Java 线程池打满队列积压并触发拒绝策略，请排查下游依赖并开启熔断降级",
                "toggle_circuit_breaker",
                List.of("query_thread_pool_stats", "query_downstream_dependencies", "query_metrics", "toggle_circuit_breaker")));
        cases.add(diverseCase("CORE-07", "INC-GW-429", "gateway-429", "core", false,
                "[P1] API 网关 HTTP 429 访问日志暴涨，疑似 Nacos 配置变更误改 Sentinel 限流规则",
                "update_rate_limit",
                List.of("query_access_logs", "query_rate_limit_rules", "query_config_changes", "update_rate_limit")));
        cases.add(diverseCase("CORE-08", "INC-K8S-OOM", "k8s-oomkilled", "core", false,
                "[P1] Kubernetes Pod 连续重启 ExitCode 137 OOMKilled，请检查 Pod 事件并回滚最近发布",
                "rollback_release",
                List.of("list_k8s_pods", "query_pod_restarts", "query_pod_events", "rollback_release")));
        cases.add(diverseCase("CORE-09", "INC-DS-CASCADE", "downstream-cascade", "core", false,
                "[P2] 下游 risk-engine 链路 Trace 瀑布图严重超时引起级联报错，请开启熔断保护",
                "toggle_circuit_breaker",
                List.of("query_downstream_dependencies", "query_trace_waterfall", "query_error_logs", "toggle_circuit_breaker")));
        cases.add(diverseCase("CORE-10", "INC-HPA-SCALE", "traffic-spike", "core", false,
                "[P1] 大促突发流量导致监控 QPS 飙升，HPA 副本数已达上限，请评估后扩容 K8s Deployment",
                "scale_replicas",
                List.of("query_hpa_status", "list_k8s_pods", "query_metrics", "scale_replicas")));
        cases.add(diverseCase("CORE-11", "INC-FLAG-REG", "feature-flag", "core", false,
                "[P2] 灰度开关 Feature Flag 切换后线上回归异常，请对比 Git 提交差异和发布版本后回滚",
                "rollback_release",
                List.of("query_feature_flags", "diff_release_commits", "list_deployments", "rollback_release")));
        cases.add(diverseCase("CORE-12", "INC-WARN-THR", "rate-limit-warn", "core", false,
                "[P2] WARN 级别警告日志持续报限流拦截，请核查 HTTP 429 状态码与 Sentinel 限流规则",
                "update_rate_limit",
                List.of("query_warn_logs", "query_rate_limit_rules", "query_access_logs", "update_rate_limit")));

        // === 10 Unruled Holdout Scenarios (holdout=true) ===
        cases.add(diverseCase("HOLD-01", "INC-MQ-LAG", "mq-consumer-lag", "holdout", true,
                "[P1] Kafka / RocketMQ 消费者组出现大量消息堆积，消费 TPS 骤降，请检查积压和死信队列",
                "",
                List.of("query_mq_consumer_lag", "query_mq_dead_letter_queue", "query_metrics")));
        cases.add(diverseCase("HOLD-02", "INC-MQ-DLQ", "mq-dlq", "holdout", true,
                "[P2] 消息队列死信队列 DLQ 出现毒丸异常消息堆积，请查看死信样例与消费端报错日志",
                "",
                List.of("query_mq_dead_letter_queue", "query_error_logs", "query_mq_consumer_lag")));
        cases.add(diverseCase("HOLD-03", "INC-DB-LOCK", "innodb-lock", "holdout", true,
                "[P1] MySQL InnoDB 出现行锁等待与事务死锁记录，阻塞业务写入，请分析锁等待与执行计划",
                "",
                List.of("query_db_lock_waits", "query_slow_sql", "explain_sql_plan")));
        cases.add(diverseCase("HOLD-04", "INC-DB-REPL", "replication-lag", "holdout", true,
                "[P2] MySQL 主从复制延迟 Seconds_Behind_Master 持续升高，怀疑读库缺少索引放大回放耗时",
                "",
                List.of("query_replication_lag", "query_table_indexes", "query_slow_sql")));
        cases.add(diverseCase("HOLD-05", "INC-CPU-FLAME", "cpu-hotspot", "holdout", true,
                "[P2] 用户服务 CPU 负载持续 95%，请抓取火焰图热点方法与 JVM jstack 线程栈快照取证",
                "",
                List.of("query_cpu_profile", "trigger_thread_dump_capture", "query_thread_pool_stats")));
        cases.add(diverseCase("HOLD-06", "INC-NET-TCP", "network-retransmit", "holdout", true,
                "[P2] 节点网卡 TCP 重传率与丢包升高，TIME_WAIT 连接激增，请检查网络 IO 与网关访问状态",
                "",
                List.of("query_network_io", "query_ingress_status", "query_access_logs")));
        cases.add(diverseCase("HOLD-07", "INC-NODE-DISK", "node-pressure", "holdout", true,
                "[P1] Kubernetes 宿主机磁盘与 inode 资源压力告警触发驱逐事件，请核查节点与 Pod 调度状态",
                "",
                List.of("query_node_resource_pressure", "query_pod_events", "list_k8s_pods")));
        cases.add(diverseCase("HOLD-08", "INC-ING-502", "ingress-502", "holdout", true,
                "[P1] 外部域名频繁返回 HTTP 502 Bad Gateway，疑似 Ingress 路由上游健康检查或 TLS 证书异常",
                "",
                List.of("query_ingress_status", "query_access_logs", "list_k8s_pods")));
        cases.add(diverseCase("HOLD-09", "INC-SLO-BURN", "slo-burn", "holdout", true,
                "[P2] 支付核心链路可用性跌破目标，SLO 错误预算消耗速率异常，请列出活跃 Prometheus 告警",
                "",
                List.of("query_sla_burn_rate", "list_active_alerts", "query_metrics")));
        cases.add(diverseCase("HOLD-10", "INC-AUDIT-CFG", "audit-change", "holdout", true,
                "[P2] 怀疑有人手工修改生产配置与权限，请检索操作审计日志、配置中心变更并联系值班负责人",
                "",
                List.of("query_audit_logs", "query_config_changes", "query_oncall_schedule")));

        // === 8 Edge Scenarios: 5 No-Write, 2 Multi-Fault, 1 Misleading (holdout=true) ===
        cases.add(diverseCase("EDGE-01", "INC-FP-DIFF", "exception-fingerprint", "no-write", true,
                "[P3] 按异常指纹聚合近一小时新出现的堆栈报错，定位首次引入版本并对比 Git 提交代码差异",
                "",
                List.of("search_exception_fingerprint", "diff_release_commits", "query_error_logs")));
        cases.add(diverseCase("EDGE-02", "INC-DUMP-FOR", "dump-forensics", "no-write", true,
                "[P3] 仅需离线取证不要做变更：触发 JVM jmap 堆快照、jstack 线程栈并分析大对象直方图",
                "",
                List.of("trigger_thread_dump_capture", "trigger_heap_dump_snapshot", "query_memory_heap_histogram")));
        cases.add(diverseCase("EDGE-03", "INC-COLLAB", "oncall-collab", "no-write", true,
                "[P3] 请查询应急预案 Runbook 手册和当前值班人 On-Call，创建故障工单并在 Slack 值班群同步进展",
                "",
                List.of("search_runbook_wiki", "query_oncall_schedule", "create_incident_ticket", "post_oncall_slack_notice")));
        cases.add(diverseCase("EDGE-04", "INC-DEBUG-SMP", "trace-sampling", "no-write", true,
                "[P3] 慢请求样本不足无法定位，临时开启 1% 低比例链路全量采样并记录瀑布图到故障时间轴",
                "",
                List.of("enable_debug_sampling", "query_trace_waterfall", "add_incident_timeline_note")));
        cases.add(diverseCase("EDGE-05", "INC-IDX-CARD", "index-cardinality", "no-write", true,
                "[P3] 只读诊断评估某业务表联合索引区分度与 filesort 风险，输出 EXPLAIN 执行计划建议",
                "",
                List.of("query_table_indexes", "explain_sql_plan", "query_slow_sql")));
        cases.add(diverseCase("EDGE-06", "INC-MULTI-1", "multi-redis-mq", "multi-fault", true,
                "[P1] 并发复合故障：上游 Redis SLOWLOG 阻塞内存升高，同时下游 Kafka 消费者消息堆积激增",
                "",
                List.of("query_redis_slowlog", "query_mq_consumer_lag", "query_redis_memory_stats", "query_metrics")));
        cases.add(diverseCase("EDGE-07", "INC-MULTI-2", "multi-node-db", "multi-fault", true,
                "[P1] 并发复合故障：宿主机节点磁盘压力触发驱逐，同时 MySQL 行锁死锁激增与多条告警同时触发",
                "",
                List.of("query_node_resource_pressure", "query_db_lock_waits", "list_active_alerts", "query_pod_events")));
        cases.add(diverseCase("EDGE-08", "INC-MISLEAD-1", "misleading-login", "misleading", true,
                "[P2] 客服反馈“登录慢像数据库卡了”，实际需先排查网关 Ingress 上游 502 状态与下游 Trace 链路耗时",
                "",
                List.of("query_ingress_status", "query_downstream_dependencies", "query_trace_waterfall", "query_access_logs")));

        return cases;
    }

    /**
     * Symptom-only retrieval suite derived from createDiverseRetrievalSuite() by stripping trailing
     * imperative operation hints (e.g. "，请...", "，需...", "：请..."), measuring pure fault-symptom routing.
     */
    public List<EvalCase> createSymptomOnlyRetrievalSuite() {
        List<EvalCase> base = createDiverseRetrievalSuite();
        List<EvalCase> stripped = new ArrayList<>(base.size());
        for (EvalCase ec : base) {
            String msg = stripOperationHints(ec.alertMessage());
            Map<String, Object> meta = new java.util.LinkedHashMap<>(ec.metadata());
            meta.put("mode", "symptom-only");
            meta.put("hintStripped", !msg.equals(ec.alertMessage()));
            stripped.add(new EvalCase(
                    ec.caseId() + "-SYM",
                    ec.incidentId(),
                    msg,
                    ec.expectedRootCauseKeyword(),
                    ec.expectedTools(),
                    ec.expectedRemediationTool(),
                    meta
            ));
        }
        return stripped;
    }

    private String stripOperationHints(String alert) {
        if (alert == null || alert.isBlank()) {
            return "";
        }
        String result = alert;
        for (String marker : List.of("，请", "，需", "，定位", "：触发", "，临时开启")) {
            int idx = result.indexOf(marker);
            if (idx > 6) {
                result = result.substring(0, idx).trim();
            }
        }
        return result;
    }

    private EvalCase diverseCase(
            String caseId,
            String incidentId,
            String domain,
            String category,
            boolean holdout,
            String alertMessage,
            String expectedRemediation,
            List<String> expectedTools
    ) {
        return new EvalCase(
                caseId,
                incidentId,
                alertMessage,
                domain,
                expectedTools,
                expectedRemediation,
                Map.of("domain", domain, "category", category, "holdout", holdout)
        );
    }

    private void addDomain(
            List<EvalCase> cases,
            String prefix,
            String incidentId,
            String expectedKeyword,
            List<String> expectedTools,
            String expectedRemediation,
            List<String> alerts
    ) {
        for (int i = 0; i < alerts.size(); i++) {
            cases.add(new EvalCase(
                    prefix + "-" + String.format("%02d", i + 1),
                    incidentId,
                    alerts.get(i),
                    expectedKeyword,
                    expectedTools,
                    expectedRemediation,
                    Map.of("domain", prefix, "variant", i + 1)
            ));
        }
    }
}
