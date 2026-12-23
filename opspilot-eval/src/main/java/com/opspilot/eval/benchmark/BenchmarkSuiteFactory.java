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
