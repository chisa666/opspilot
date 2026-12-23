package com.opspilot.sandbox;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Isolated Docker container warm-pool executor using an ALREADY-CACHED local image (never pulls).
 * Uses the local Docker daemon via the active CLI context (works seamlessly with Windows named pipes
 * like npipe:////./pipe/dockerDesktopLinuxEngine as well as Linux/macOS Unix sockets).
 * Enforces --network none, memory limit, CPU limit, PIDs limit, command guardrails, and timeouts.
 * Force-removes every container it created on @PreDestroy so zero orphan containers remain.
 */
@Component
@ConditionalOnProperty(name = "opspilot.sandbox.mode", havingValue = "docker")
public class DockerWarmPoolSandboxExecutor implements SandboxExecutor {

    private static final Logger log = LoggerFactory.getLogger(DockerWarmPoolSandboxExecutor.class);
    private static final int MAX_OUTPUT_BYTES = 32768;

    private final SandboxPoolProperties properties;
    private final BlockingQueue<String> warmPool = new LinkedBlockingQueue<>();
    private final Set<String> ownedContainers = ConcurrentHashMap.newKeySet();
    private final ExecutorService replenisher = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicLong totalExecutions = new AtomicLong(0);
    private final AtomicLong totalLatencyMs = new AtomicLong(0);

    public DockerWarmPoolSandboxExecutor(SandboxPoolProperties properties) {
        this.properties = properties;
    }

    @PostConstruct
    public void init() {
        log.info("Initializing Docker warm pool: image={}, size={}, network=none, mem={}MB, cpus={}, pids={}",
                properties.getDockerImage(), properties.getWarmPoolSize(),
                properties.getMemoryLimitMb(), formatCpus(), properties.getPidsLimit());
        for (int i = 0; i < properties.getWarmPoolSize(); i++) {
            try {
                warmPool.offer(createWarmContainer());
            } catch (Exception ex) {
                log.warn("Failed to pre-warm sandbox container #{}: {}", i + 1, ex.getMessage());
            }
        }
        log.info("Docker warm pool ready: available={}/{}", warmPool.size(), properties.getWarmPoolSize());
    }

    private String createWarmContainer() throws Exception {
        String name = "opspilot-sbx-" + UUID.randomUUID().toString().substring(0, 8);
        List<String> cmd = List.of(
                "docker", "run", "-d",
                "--pull=never",
                "--name", name,
                "--label", "app=opspilot-sandbox",
                "--network", "none",
                "--memory", properties.getMemoryLimitMb() + "m",
                "--cpus", formatCpus(),
                "--pids-limit", String.valueOf(properties.getPidsLimit()),
                properties.getDockerImage(),
                "sh", "-c", "sleep 3600"
        );
        CmdResult res = runProcess(cmd, 20);
        if (res.exitCode != 0) {
            throw new IllegalStateException("docker run failed (exit=" + res.exitCode + "): " + res.stderr);
        }
        ownedContainers.add(name);
        return name;
    }

    @Override
    public SandboxResult execute(SandboxRequest request) {
        long start = System.currentTimeMillis();
        String script = request.script() == null ? "" : request.script().trim();
        if (script.isEmpty()) {
            return record(new SandboxResult(false, 1, "", "Script cannot be empty",
                    System.currentTimeMillis() - start, mode()));
        }

        String blocked = LocalMockSandboxExecutor.checkBlockedKeyword(script);
        if (blocked != null) {
            return record(new SandboxResult(false, 126, "",
                    "Blocked by sandbox guardrail: contains forbidden pattern '" + blocked + "'",
                    System.currentTimeMillis() - start, mode()));
        }

        String containerName = warmPool.poll();
        boolean healthy = false;
        try {
            if (containerName == null) {
                containerName = createWarmContainer();
            }
            long timeoutSec = Math.max(1, Math.min(request.timeoutSeconds(), properties.getTimeoutSeconds()));
            CmdResult res = runProcess(List.of("docker", "exec", containerName, "sh", "-c", script), timeoutSec);
            if (res.timedOut) {
                return record(new SandboxResult(false, 124, res.stdout,
                        "Sandbox execution timed out after " + timeoutSec + "s",
                        System.currentTimeMillis() - start, mode()));
            }
            healthy = true;
            return record(new SandboxResult(res.exitCode == 0, res.exitCode,
                    res.stdout, res.stderr,
                    System.currentTimeMillis() - start, mode()));
        } catch (Exception ex) {
            log.error("Docker sandbox exec failed in container {}", containerName, ex);
            return record(new SandboxResult(false, 1, "", ex.getMessage(),
                    System.currentTimeMillis() - start, mode()));
        } finally {
            if (containerName != null) {
                if (healthy && warmPool.size() < properties.getWarmPoolSize()) {
                    warmPool.offer(containerName);
                } else {
                    String toDrop = containerName;
                    replenisher.submit(() -> {
                        removeContainerQuietly(toDrop);
                        if (warmPool.size() < properties.getWarmPoolSize()) {
                            try {
                                warmPool.offer(createWarmContainer());
                            } catch (Exception ex) {
                                log.warn("Failed to replenish warm sandbox container: {}", ex.getMessage());
                            }
                        }
                    });
                }
            }
        }
    }

    private CmdResult runProcess(List<String> command, long timeoutSeconds) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        Process process = pb.start();

        ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
        Thread outThread = Thread.ofVirtual().start(() -> copyCapped(process.getInputStream(), stdoutBuf));
        Thread errThread = Thread.ofVirtual().start(() -> copyCapped(process.getErrorStream(), stderrBuf));

        boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            outThread.join(1000);
            errThread.join(1000);
            return new CmdResult(124, true,
                    stdoutBuf.toString(StandardCharsets.UTF_8).trim(),
                    stderrBuf.toString(StandardCharsets.UTF_8).trim());
        }
        outThread.join(2000);
        errThread.join(2000);
        return new CmdResult(process.exitValue(), false,
                stdoutBuf.toString(StandardCharsets.UTF_8).trim(),
                stderrBuf.toString(StandardCharsets.UTF_8).trim());
    }

    private void copyCapped(InputStream in, ByteArrayOutputStream out) {
        try {
            byte[] buf = new byte[1024];
            int read;
            while ((read = in.read(buf)) != -1) {
                int remaining = MAX_OUTPUT_BYTES - out.size();
                if (remaining > 0) {
                    out.write(buf, 0, Math.min(read, remaining));
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void removeContainerQuietly(String containerName) {
        if (containerName == null) {
            return;
        }
        try {
            runProcess(List.of("docker", "rm", "-f", containerName), 10);
        } catch (Exception ignored) {
        } finally {
            ownedContainers.remove(containerName);
        }
    }

    @PreDestroy
    public void destroy() {
        log.info("Cleaning up {} Docker sandbox containers", ownedContainers.size());
        for (String name : Set.copyOf(ownedContainers)) {
            removeContainerQuietly(name);
        }
        replenisher.close();
    }

    private String formatCpus() {
        double cpus = properties.getCpuNanoLimit() / 1_000_000_000.0;
        return String.format("%.2f", cpus);
    }

    private SandboxResult record(SandboxResult result) {
        totalExecutions.incrementAndGet();
        totalLatencyMs.addAndGet(result.latencyMs());
        return result;
    }

    @Override
    public String mode() {
        return "docker-warm-pool";
    }

    @Override
    public Map<String, Object> stats() {
        long execs = totalExecutions.get();
        double avgMs = execs == 0 ? 0.0 : Math.round(((double) totalLatencyMs.get() / execs) * 10.0) / 10.0;
        return Map.of(
                "mode", mode(),
                "image", properties.getDockerImage(),
                "warmPoolSize", properties.getWarmPoolSize(),
                "availableWarmContainers", warmPool.size(),
                "ownedContainers", ownedContainers.size(),
                "networkMode", "none",
                "memoryLimitMb", properties.getMemoryLimitMb(),
                "totalExecutions", execs,
                "avgLatencyMs", avgMs
        );
    }

    private record CmdResult(int exitCode, boolean timedOut, String stdout, String stderr) {
    }
}
