package com.opspilot.mcp.scenario;

import com.opspilot.common.model.IncidentScenario;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Rich deterministic repository of 5 microservice production incident scenarios.
 */
@Component
public class SimulatedIncidentStore {

    private final Map<String, IncidentScenario> scenarios = new LinkedHashMap<>();

    public SimulatedIncidentStore() {
        register(new IncidentScenario(
                "INC-001",
                "order-service",
                "P1",
                "订单服务 P99 延迟飙升至 4.2s 且 500 错误率达 18%",
                "告警触发：[P1] order-service 接口 POST /api/orders/query 的 P99 延迟飙升至 4200ms，HTTP 500 错误率达 18.4%，HikariCP 连接池活跃连接数占满 (50/50)。",
                Map.of(
                        "service", "order-service",
                        "p99_latency_ms", 4210,
                        "error_rate_pct", 18.4,
                        "qps", 620,
                        "cpu_usage_pct", 68.2,
                        "db_pool_active", 50,
                        "db_pool_max", 50,
                        "db_pool_pending", 137
                ),
                List.of(
                        "2026-12-23T19:01:12Z ERROR [order-service] HikariPool-1 - Connection is not available, request timed out after 3000ms (total=50, active=50, waiting=137)",
                        "2026-12-23T19:01:14Z ERROR [order-service] OrderQueryController - SQLTransientConnectionException while executing listOrdersByDateRange",
                        "2026-12-23T19:01:18Z WARN  [order-service] SlowQueryInterceptor - Query took 3840ms: SELECT * FROM t_order WHERE user_id = ? AND status IN (...) ORDER BY updated_at DESC"
                ),
                List.of(
                        Map.of("version", "v2.4.1", "deployedAt", "2026-12-23T18:52:00Z", "author", "zhangsan", "changeSummary", "新增按状态+更新时间筛选订单列表，未加联合索引"),
                        Map.of("version", "v2.4.0", "deployedAt", "2026-12-21T14:20:00Z", "author", "lisi", "changeSummary", "常规 bugfix，线上稳定运行 48 小时")
                ),
                List.of(
                        Map.of(
                                "sql", "SELECT * FROM t_order WHERE user_id = ? AND status IN ('PAID','SHIPPED') ORDER BY updated_at DESC LIMIT 50",
                                "avg_ms", 3620,
                                "rows_examined", 1840000,
                                "index_used", "NONE (Full Table Scan)"
                        )
                ),
                "v2.4.1 版本引入缺少联合索引的全表扫描慢 SQL，高并发下耗尽 HikariCP 数据库连接池导致 P99 飙升与 500 错误。",
                "rollback_release",
                Map.of("service", "order-service", "targetVersion", "v2.4.0")
        ));

        register(new IncidentScenario(
                "INC-002",
                "product-service",
                "P1",
                "商品详情页 Redis 热键击穿引发 DB CPU 100%",
                "告警触发：[P1] product-service Redis 节点 CPU 突增至 96%，同时商品主库 MySQL CPU 打满至 99%，GET /api/products/{id} 出现大量超时。",
                Map.of(
                        "service", "product-service",
                        "p99_latency_ms", 2850,
                        "error_rate_pct", 11.7,
                        "redis_cpu_pct", 96.4,
                        "redis_hotkey", "product:detail:10086",
                        "redis_hotkey_qps", 48000,
                        "mysql_cpu_pct", 99.1,
                        "cache_hit_rate_pct", 41.3
                ),
                List.of(
                        "2026-12-23T19:02:05Z WARN  [product-service] CacheLoader - Cache miss burst for key=product:detail:10086 (missCount=12400/s)",
                        "2026-12-23T19:02:09Z ERROR [product-service] JedisCluster - Read timed out waiting for redis-node-03",
                        "2026-12-23T19:02:11Z ERROR [product-service] ProductServiceImpl - Too many concurrent DB fallback queries for skuId=10086"
                ),
                List.of(
                        Map.of("version", "v3.1.2", "deployedAt", "2026-12-23T12:00:00Z", "author", "wangwu", "changeSummary", "调整活动商品缓存 TTL 为固定 600s"),
                        Map.of("version", "v3.1.1", "deployedAt", "2026-12-19T10:00:00Z", "author", "wangwu", "changeSummary", "上线秒杀活动基础接口")
                ),
                List.of(
                        Map.of(
                                "sql", "SELECT * FROM t_product_detail WHERE sku_id = 10086",
                                "avg_ms", 420,
                                "rows_examined", 1,
                                "qps_on_db", 8200
                        )
                ),
                "大促热点商品 key product:detail:10086 失效引发缓存击穿与 Redis 单分片热点，穿透流量打满 MySQL CPU。",
                "update_rate_limit",
                Map.of("service", "product-service", "resource", "product:detail:10086", "qpsLimit", 5000, "enableLocalCache", true)
        ));

        register(new IncidentScenario(
                "INC-003",
                "payment-service",
                "P1",
                "支付服务 JVM 老年代持续上涨触发频繁 Full GC / OOM",
                "告警触发：[P1] payment-service 多个 Pod 连续发生 Full GC，老年代使用率 98%，每分钟触发 OutOfMemoryError 并出现容器重启。",
                Map.of(
                        "service", "payment-service",
                        "p99_latency_ms", 5100,
                        "error_rate_pct", 9.5,
                        "jvm_heap_used_pct", 98.2,
                        "full_gc_per_min", 14,
                        "pod_restarts_15m", 6,
                        "retained_class", "com.pay.audit.ReceiptSnapshotBuffer"
                ),
                List.of(
                        "2026-12-23T19:03:01Z ERROR [payment-service] java.lang.OutOfMemoryError: Java heap space",
                        "2026-12-23T19:03:05Z WARN  [payment-service] GCMonitor - Pause Full (G1 Compaction Pause) 2430ms, heap 4012M->3980M",
                        "2026-12-23T19:03:10Z WARN  [payment-service] AuditCache - Static ConcurrentHashMap entries grew to 2,840,000 without eviction"
                ),
                List.of(
                        Map.of("version", "v5.0.3", "deployedAt", "2026-12-23T17:40:00Z", "author", "zhaoliu", "changeSummary", "引入本地对账快照缓存 AuditCache，使用静态 Map 未配置上限与过期"),
                        Map.of("version", "v5.0.2", "deployedAt", "2026-12-20T09:15:00Z", "author", "zhaoliu", "changeSummary", "优化渠道对账重试逻辑")
                ),
                List.of(),
                "v5.0.3 新增静态无界 ConcurrentHashMap 对账快照缓存导致内存泄漏，触发频繁 Full GC 与 OOM 重启。",
                "rollback_release",
                Map.of("service", "payment-service", "targetVersion", "v5.0.2")
        ));

        register(new IncidentScenario(
                "INC-004",
                "checkout-service",
                "P2",
                "结算服务受下游风控超时级联拖垮",
                "告警触发：[P2] checkout-service 线程池活跃线程 100%，请求大量排队，下游 risk-engine P99 超时至 8s。",
                Map.of(
                        "service", "checkout-service",
                        "p99_latency_ms", 7900,
                        "error_rate_pct", 24.1,
                        "tomcat_busy_threads", 200,
                        "tomcat_max_threads", 200,
                        "downstream_service", "risk-engine",
                        "downstream_p99_ms", 8100,
                        "circuit_breaker_state", "CLOSED"
                ),
                List.of(
                        "2026-12-23T19:04:01Z ERROR [checkout-service] RiskClient - ReadTimeoutException calling http://risk-engine/api/v1/score after 8000ms",
                        "2026-12-23T19:04:03Z WARN  [checkout-service] RetryInterceptor - Retrying POST /api/v1/score (attempt 3/3) amplifying load",
                        "2026-12-23T19:04:05Z ERROR [checkout-service] DispatcherServlet - Tomcat thread pool exhausted (200/200)"
                ),
                List.of(
                        Map.of("version", "v1.9.4", "deployedAt", "2026-12-22T21:00:00Z", "author", "chenqi", "changeSummary", "调高风控超时至 8s 并开启 3 次重试，误关闭熔断器"),
                        Map.of("version", "v1.9.3", "deployedAt", "2026-12-18T16:30:00Z", "author", "chenqi", "changeSummary", "正常版本，超时 800ms 且开启熔断降级")
                ),
                List.of(),
                "下游 risk-engine 抖动叠加上游超时过大（8s）、3 次重试风暴与熔断关闭，导致 checkout-service 线程池耗尽发生级联雪崩。",
                "rollback_release",
                Map.of("service", "checkout-service", "targetVersion", "v1.9.3")
        ));

        register(new IncidentScenario(
                "INC-005",
                "gateway-service",
                "P1",
                "API 网关误配全局限流阈值引发 429 风暴",
                "告警触发：[P1] gateway-service 返回 HTTP 429 Too Many Requests 比例突增至 62%，全站正常业务流量被大面积拦截。",
                Map.of(
                        "service", "gateway-service",
                        "http_429_rate_pct", 62.3,
                        "current_qps", 15400,
                        "configured_global_qps_limit", 5000,
                        "expected_global_qps_limit", 30000,
                        "p99_latency_ms", 45
                ),
                List.of(
                        "2026-12-23T19:05:00Z WARN  [gateway-service] SentinelRateLimiter - Blocked request route=global-api reason=FlowException (limit=5000, cur=15400)",
                        "2026-12-23T19:05:02Z ERROR [gateway-service] ConfigWatcher - Config change applied by ops-bot: global.qps.limit 30000 -> 5000"
                ),
                List.of(
                        Map.of("version", "cfg-20261223-1904", "deployedAt", "2026-12-23T19:04:40Z", "author", "ops-manual", "changeSummary", "灰度压测配置误推送至生产环境，将 global.qps.limit 从 30000 降至 5000"),
                        Map.of("version", "cfg-20261220-1100", "deployedAt", "2026-12-20T11:00:00Z", "author", "sre-team", "changeSummary", "生产基线配置 global.qps.limit=30000")
                ),
                List.of(),
                "生产网关全局限流阈值被误配为 5000 QPS（正常峰值 15400+），导致正常流量触发 429 限流风暴。",
                "update_rate_limit",
                Map.of("service", "gateway-service", "resource", "global-api", "qpsLimit", 30000)
        ));
    }

    private void register(IncidentScenario scenario) {
        scenarios.put(scenario.incidentId(), scenario);
    }

    public Collection<IncidentScenario> findAll() {
        return Collections.unmodifiableCollection(scenarios.values());
    }

    public Optional<IncidentScenario> findById(String incidentId) {
        if (incidentId == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(scenarios.get(incidentId));
    }

    public Optional<IncidentScenario> findByService(String serviceName) {
        if (serviceName == null) {
            return Optional.empty();
        }
        return scenarios.values().stream()
                .filter(s -> s.serviceName().equalsIgnoreCase(serviceName))
                .findFirst();
    }
}
