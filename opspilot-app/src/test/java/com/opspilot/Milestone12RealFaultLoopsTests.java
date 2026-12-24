package com.opspilot;

import com.opspilot.common.model.ToolDescriptor;
import com.opspilot.core.live.ThreadPoolChaosTargetService;
import com.opspilot.core.routing.HybridToolRouter;
import com.opspilot.core.routing.ToolRouteResult;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class Milestone12RealFaultLoopsTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ThreadPoolChaosTargetService threadPoolTarget;

    @Autowired
    private HybridToolRouter toolRouter;

    @Test
    @SuppressWarnings("unchecked")
    void threadPoolExhaustionCircuitBreakerDrainAndRecoveryWorkEndToEnd() throws Exception {
        try {
            Map<String, Object> inj = threadPoolTarget.injectSaturation(28, 30);
            assertThat(inj.get("injected")).isEqualTo(true);
            assertThat(((Number) inj.get("rejected")).intValue()).isGreaterThanOrEqualTo(4);

            Map<String, Object> satSnap = (Map<String, Object>) inj.get("snapshot");
            assertThat(((Number) satSnap.get("activeCount")).intValue()).isEqualTo(4);
            assertThat(((Number) satSnap.get("queueSize")).intValue()).isEqualTo(20);
            assertThat(satSnap.get("saturated")).isEqualTo(true);

            // Recovery check while saturated MUST report recovered=false
            mockMvc.perform(post("/api/chaos/verify-recovery")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"target\":\"thread-pool\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.recovered").value(false));

            // Apply controlled circuit breaker OPEN -> interrupts/drains all blocked tasks
            Map<String, Object> cb = threadPoolTarget.applyCircuitBreaker("OPEN");
            assertThat(((Number) cb.get("cancelledTasks")).intValue()).isGreaterThan(0);
            Map<String, Object> after = (Map<String, Object>) cb.get("after");
            assertThat(((Number) after.get("activeCount")).intValue()).isEqualTo(0);
            assertThat(((Number) after.get("queueSize")).intValue()).isEqualTo(0);
            assertThat(after.get("saturated")).isEqualTo(false);

            // Close circuit breaker and confirm clean recovery probe passes
            threadPoolTarget.applyCircuitBreaker("CLOSED");
            mockMvc.perform(post("/api/chaos/verify-recovery")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"target\":\"thread-pool\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.recovered").value(true));
        } finally {
            threadPoolTarget.applyCircuitBreaker("OPEN");
            threadPoolTarget.applyCircuitBreaker("CLOSED");
        }
    }

    @Test
    void threadPoolChaosRestEndpointsExposeLiveStatus() throws Exception {
        try {
            mockMvc.perform(post("/api/chaos/thread-pool-exhaustion")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"taskCount\":28,\"holdSeconds\":20}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.injected").value(true))
                    .andExpect(jsonPath("$.snapshot.saturated").value(true));

            mockMvc.perform(get("/api/chaos/thread-pool/status"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.service").value("order-worker"))
                    .andExpect(jsonPath("$.maxPoolSize").value(4))
                    .andExpect(jsonPath("$.queueCapacity").value(20));
        } finally {
            threadPoolTarget.applyCircuitBreaker("OPEN");
            threadPoolTarget.applyCircuitBreaker("CLOSED");
        }
    }

    @Test
    void toolRouterIncludesThreadPoolAndCircuitBreakerTools() {
        ToolRouteResult res = toolRouter.route(
                "order-worker 线程池打满队列积压触发 RejectedExecutionException 需开启熔断", 8
        );
        List<String> names = res.selectedTools().stream().map(ToolDescriptor::name).toList();
        assertThat(names).contains("query_thread_pool_stats", "toggle_circuit_breaker");
    }
}
