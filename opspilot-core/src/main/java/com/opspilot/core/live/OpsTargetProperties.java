package com.opspilot.core.live;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Configuration describing real local infrastructure targets monitored in live telemetry mode.
 */
@Component
@ConfigurationProperties(prefix = "opspilot.targets")
public class OpsTargetProperties {
    private String gitRepoPath = "f:/Project/opspilot";
    private List<String> monitoredContainers = List.of("postgres", "redis");
    private List<String> serviceCatalog = List.of("postgres", "redis", "opspilot-jvm", "order-worker", "docker-host");

    public String getGitRepoPath() {
        return gitRepoPath;
    }

    public void setGitRepoPath(String gitRepoPath) {
        this.gitRepoPath = gitRepoPath;
    }

    public List<String> getMonitoredContainers() {
        return monitoredContainers;
    }

    public void setMonitoredContainers(List<String> monitoredContainers) {
        this.monitoredContainers = monitoredContainers;
    }

    public List<String> getServiceCatalog() {
        return serviceCatalog;
    }

    public void setServiceCatalog(List<String> serviceCatalog) {
        this.serviceCatalog = serviceCatalog;
    }
}
