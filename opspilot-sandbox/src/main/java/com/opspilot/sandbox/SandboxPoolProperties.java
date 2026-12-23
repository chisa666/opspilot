package com.opspilot.sandbox;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Configuration properties for the sandbox executor and Docker warm pool.
 */
@Component
@ConfigurationProperties(prefix = "opspilot.sandbox")
public class SandboxPoolProperties {
    private String mode = "local";
    private String dockerImage = "eclipse-temurin:17-jre";
    private int warmPoolSize = 2;
    private long memoryLimitMb = 128;
    private long cpuNanoLimit = 500_000_000L; // 0.5 vCPU
    private long pidsLimit = 64;
    private int timeoutSeconds = 15;

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public String getDockerImage() {
        return dockerImage;
    }

    public void setDockerImage(String dockerImage) {
        this.dockerImage = dockerImage;
    }

    public int getWarmPoolSize() {
        return warmPoolSize;
    }

    public void setWarmPoolSize(int warmPoolSize) {
        this.warmPoolSize = warmPoolSize;
    }

    public long getMemoryLimitMb() {
        return memoryLimitMb;
    }

    public void setMemoryLimitMb(long memoryLimitMb) {
        this.memoryLimitMb = memoryLimitMb;
    }

    public long getCpuNanoLimit() {
        return cpuNanoLimit;
    }

    public void setCpuNanoLimit(long cpuNanoLimit) {
        this.cpuNanoLimit = cpuNanoLimit;
    }

    public long getPidsLimit() {
        return pidsLimit;
    }

    public void setPidsLimit(long pidsLimit) {
        this.pidsLimit = pidsLimit;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }
}
