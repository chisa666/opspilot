package com.opspilot.sandbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-Docker deterministic sandbox executor used in local/test profiles.
 */
@Component
@ConditionalOnProperty(name = "opspilot.sandbox.mode", havingValue = "local", matchIfMissing = true)
public class LocalMockSandboxExecutor implements SandboxExecutor {

    private static final Logger log = LoggerFactory.getLogger(LocalMockSandboxExecutor.class);
    static final Set<String> BLOCKED_KEYWORDS = Set.of("rm -rf", "mkfs", "dd if=", "shutdown", "reboot", ":(){");

    private final AtomicLong totalExecutions = new AtomicLong(0);
    private final AtomicLong totalLatencyMs = new AtomicLong(0);

    @Override
    public SandboxResult execute(SandboxRequest request) {
        long start = System.currentTimeMillis();
        String script = request.script() == null ? "" : request.script().trim();
        if (script.isEmpty()) {
            return record(new SandboxResult(false, 1, "", "Script cannot be empty",
                    System.currentTimeMillis() - start, mode()));
        }

        String blocked = checkBlockedKeyword(script);
        if (blocked != null) {
            log.warn("Sandbox blocked dangerous command for runId={}: {}", request.runId(), blocked);
            return record(new SandboxResult(false, 126, "",
                    "Blocked by sandbox guardrail: contains forbidden pattern '" + blocked + "'",
                    System.currentTimeMillis() - start, mode()));
        }

        String stdout = "[mock-sandbox] Executed " + request.language()
                + " snippet (" + script.length() + " chars) for run " + request.runId() + " successfully.";
        return record(new SandboxResult(true, 0, stdout, "",
                System.currentTimeMillis() - start, mode()));
    }

    static String checkBlockedKeyword(String script) {
        String lower = script.toLowerCase();
        for (String blocked : BLOCKED_KEYWORDS) {
            if (lower.contains(blocked)) {
                return blocked;
            }
        }
        return null;
    }

    private SandboxResult record(SandboxResult result) {
        totalExecutions.incrementAndGet();
        totalLatencyMs.addAndGet(result.latencyMs());
        return result;
    }

    @Override
    public String mode() {
        return "local-mock";
    }

    @Override
    public Map<String, Object> stats() {
        long execs = totalExecutions.get();
        double avgMs = execs == 0 ? 0.0 : Math.round(((double) totalLatencyMs.get() / execs) * 10.0) / 10.0;
        return Map.of(
                "mode", mode(),
                "totalExecutions", execs,
                "avgLatencyMs", avgMs,
                "warmPoolSize", 0,
                "availableWarmContainers", 0
        );
    }
}
