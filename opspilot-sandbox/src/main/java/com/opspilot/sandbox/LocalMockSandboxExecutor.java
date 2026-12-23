package com.opspilot.sandbox;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Zero-Docker deterministic sandbox executor used in Milestone 1 and local/test profiles.
 * Replaced by a docker-java container warm pool in Milestone 4 when opspilot.sandbox.mode=docker.
 */
@Component
public class LocalMockSandboxExecutor implements SandboxExecutor {

    private static final Logger log = LoggerFactory.getLogger(LocalMockSandboxExecutor.class);
    private static final Set<String> BLOCKED_KEYWORDS = Set.of("rm -rf", "mkfs", "dd if=", "shutdown", "reboot");

    @Override
    public SandboxResult execute(SandboxRequest request) {
        long start = System.currentTimeMillis();
        String script = request.script() == null ? "" : request.script().trim();
        if (script.isEmpty()) {
            return new SandboxResult(false, 1, "", "Script cannot be empty",
                    System.currentTimeMillis() - start, mode());
        }

        String lower = script.toLowerCase();
        for (String blocked : BLOCKED_KEYWORDS) {
            if (lower.contains(blocked)) {
                log.warn("Sandbox blocked dangerous command for runId={}: {}", request.runId(), blocked);
                return new SandboxResult(false, 126, "",
                        "Blocked by sandbox guardrail: contains forbidden pattern '" + blocked + "'",
                        System.currentTimeMillis() - start, mode());
            }
        }

        String stdout = "[mock-sandbox] Executed " + request.language()
                + " snippet (" + script.length() + " chars) for run " + request.runId() + " successfully.";
        return new SandboxResult(true, 0, stdout, "",
                System.currentTimeMillis() - start, mode());
    }

    @Override
    public String mode() {
        return "local-mock";
    }
}
