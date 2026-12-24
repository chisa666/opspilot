package com.opspilot.core.live;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Controlled Java business thread-pool exhaustion target lab (service="order-worker").
 * Uses a real bounded ThreadPoolExecutor(4, 4, ArrayBlockingQueue(20), AbortPolicy)
 * instrumented with Micrometer gauges and a controllable downstream circuit breaker.
 */
@Service
public class ThreadPoolChaosTargetService {

    private static final Logger log = LoggerFactory.getLogger(ThreadPoolChaosTargetService.class);
    private static final int POOL_SIZE = 4;
    private static final int QUEUE_CAPACITY = 20;

    private final ThreadPoolExecutor executor;
    private final Set<Future<?>> activeFutures = ConcurrentHashMap.newKeySet();
    private final AtomicLong rejectedCount = new AtomicLong(0);
    private final AtomicLong completedCount = new AtomicLong(0);
    private final AtomicLong fastFailedCount = new AtomicLong(0);
    private final AtomicBoolean circuitBreakerOpen = new AtomicBoolean(false);

    public ThreadPoolChaosTargetService(ObjectProvider<MeterRegistry> meterRegistryProvider) {
        AtomicInteger seq = new AtomicInteger(1);
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "order-worker-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        this.executor = new ThreadPoolExecutor(
                POOL_SIZE,
                POOL_SIZE,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY),
                tf,
                new ThreadPoolExecutor.AbortPolicy()
        );
        MeterRegistry registry = meterRegistryProvider.getIfAvailable();
        if (registry != null) {
            Gauge.builder("opspilot.demo.worker.active", executor, ThreadPoolExecutor::getActiveCount)
                    .description("Active worker threads in order-worker pool")
                    .register(registry);
            Gauge.builder("opspilot.demo.worker.queued", executor, e -> e.getQueue().size())
                    .description("Queued tasks waiting in order-worker bounded queue")
                    .register(registry);
            Gauge.builder("opspilot.demo.worker.pool_size", executor, ThreadPoolExecutor::getPoolSize)
                    .description("Current worker pool size")
                    .register(registry);
            Gauge.builder("opspilot.demo.worker.max_pool_size", executor, ThreadPoolExecutor::getMaximumPoolSize)
                    .description("Maximum worker pool size")
                    .register(registry);
            Gauge.builder("opspilot.demo.worker.rejected_total", rejectedCount, AtomicLong::get)
                    .description("Total rejected tasks due to AbortPolicy")
                    .register(registry);
            Gauge.builder("opspilot.demo.worker.circuit_open", circuitBreakerOpen, b -> b.get() ? 1.0 : 0.0)
                    .description("1.0 when downstream circuit breaker is OPEN, 0.0 when CLOSED")
                    .register(registry);
        }
    }

    public Map<String, Object> snapshot() {
        int active = executor.getActiveCount();
        int queued = executor.getQueue().size();
        int remaining = executor.getQueue().remainingCapacity();
        int poolSize = executor.getPoolSize();
        boolean saturated = active >= POOL_SIZE && queued > 0;
        double utilPct = Math.round((active * 1000.0) / POOL_SIZE) / 10.0;

        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("service", "order-worker");
        snap.put("corePoolSize", POOL_SIZE);
        snap.put("maxPoolSize", POOL_SIZE);
        snap.put("poolSize", poolSize);
        snap.put("activeCount", active);
        snap.put("queueSize", queued);
        snap.put("queueCapacity", QUEUE_CAPACITY);
        snap.put("queueRemainingCapacity", remaining);
        snap.put("rejectedCount", rejectedCount.get());
        snap.put("completedCount", completedCount.get());
        snap.put("fastFailedCount", fastFailedCount.get());
        snap.put("circuitBreakerOpen", circuitBreakerOpen.get());
        snap.put("utilizationPct", utilPct);
        snap.put("saturated", saturated);
        return snap;
    }

    public Map<String, Object> injectSaturation(int requestedTasks, int requestedHoldSeconds) {
        int taskCount = Math.max(6, Math.min(requestedTasks <= 0 ? 28 : requestedTasks, 40));
        int holdSeconds = Math.max(3, Math.min(requestedHoldSeconds <= 0 ? 30 : requestedHoldSeconds, 60));
        circuitBreakerOpen.set(false);

        int accepted = 0;
        int rejectedNow = 0;
        for (int i = 0; i < taskCount; i++) {
            final int taskIdx = i + 1;
            try {
                Future<?>[] holder = new Future<?>[1];
                Future<?> future = executor.submit(() -> {
                    try {
                        if (circuitBreakerOpen.get()) {
                            fastFailedCount.incrementAndGet();
                            return;
                        }
                        // Simulate stalled downstream RPC call blocking business worker thread
                        Thread.sleep(holdSeconds * 1000L);
                        completedCount.incrementAndGet();
                    } catch (InterruptedException ie) {
                        fastFailedCount.incrementAndGet();
                        Thread.currentThread().interrupt();
                    } finally {
                        if (holder[0] != null) {
                            activeFutures.remove(holder[0]);
                        }
                    }
                });
                holder[0] = future;
                activeFutures.add(future);
                accepted++;
            } catch (RejectedExecutionException rex) {
                rejectedNow++;
                rejectedCount.incrementAndGet();
                log.debug("order-worker rejected task #{}/{} (AbortPolicy)", taskIdx, taskCount);
            }
        }

        // Wait briefly for worker threads to pick up tasks and saturate queue
        try {
            Thread.sleep(60L);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("injected", true);
        result.put("target", "thread-pool");
        result.put("service", "order-worker");
        result.put("submitted", taskCount);
        result.put("accepted", accepted);
        result.put("rejected", rejectedNow);
        result.put("holdSeconds", holdSeconds);
        result.put("snapshot", snapshot());
        log.info("ChaosLab saturated order-worker pool: submitted={}, accepted={}, rejected={}",
                taskCount, accepted, rejectedNow);
        return result;
    }

    public Map<String, Object> applyCircuitBreaker(String requestedState) {
        String state = (requestedState == null || requestedState.isBlank()) ? "OPEN" : requestedState.trim().toUpperCase();
        Map<String, Object> before = snapshot();
        int cancelled = 0;

        if ("OPEN".equals(state)) {
            circuitBreakerOpen.set(true);
            List<Runnable> drained = new ArrayList<>();
            executor.getQueue().drainTo(drained);
            cancelled += drained.size();
            for (Future<?> f : new ArrayList<>(activeFutures)) {
                if (f.cancel(true)) {
                    cancelled++;
                }
                activeFutures.remove(f);
            }
            // Brief settle for interrupted workers to exit cleanly
            long deadline = System.currentTimeMillis() + 500L;
            while (System.currentTimeMillis() < deadline && executor.getActiveCount() > 0) {
                try {
                    Thread.sleep(20L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } else if ("CLOSED".equals(state)) {
            circuitBreakerOpen.set(false);
        } else {
            return Map.of(
                    "source", "java:ThreadPoolExecutor",
                    "error", "无效的熔断状态: " + state + "（仅支持 OPEN 或 CLOSED）",
                    "before", before,
                    "after", snapshot()
            );
        }

        Map<String, Object> after = snapshot();
        log.info("Applied circuit breaker state={} on order-worker (cancelledTasks={})", state, cancelled);
        return Map.of(
                "source", "java:ThreadPoolExecutor",
                "service", "order-worker",
                "circuitState", state,
                "cancelledTasks", cancelled,
                "before", before,
                "after", after
        );
    }

    public Map<String, Object> verifyRecoveryProbe() {
        long t0 = System.currentTimeMillis();
        Map<String, Object> snap = snapshot();
        boolean saturated = Boolean.TRUE.equals(snap.get("saturated"));
        int active = ((Number) snap.get("activeCount")).intValue();
        int queued = ((Number) snap.get("queueSize")).intValue();
        boolean drained = !saturated && active == 0 && queued == 0;
        boolean cbOpen = circuitBreakerOpen.get();

        String status;
        boolean mitigated;
        boolean recovered;
        long probeMs = 0L;

        if (!drained) {
            status = "NOT_RECOVERED";
            mitigated = false;
            recovered = false;
        } else if (cbOpen) {
            // Queue drained via open circuit breaker -> fault is contained, NOT fully recovered yet
            status = "MITIGATED";
            mitigated = true;
            recovered = false;
        } else {
            try {
                Future<String> probe = executor.submit(() -> "OK");
                probe.get(1, TimeUnit.SECONDS);
                probeMs = System.currentTimeMillis() - t0;
                status = "RECOVERED";
                mitigated = true;
                recovered = true;
            } catch (Exception ex) {
                status = "NOT_RECOVERED";
                mitigated = false;
                recovered = false;
            }
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("target", "thread-pool");
        res.put("status", status);
        res.put("mitigated", mitigated);
        res.put("recovered", recovered);
        res.put("circuitBreakerOpen", cbOpen);
        res.put("probeLatencyMs", probeMs);
        res.put("snapshot", snapshot());
        return res;
    }

    public boolean isCircuitBreakerOpen() {
        return circuitBreakerOpen.get();
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
