package com.opspilot.common.model;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Execution state carried across nodes of the OpsPilot StateGraph.
 */
public class GraphState {
    private String runId;
    private String incidentId;
    private String serviceName;
    private String alertMessage;
    private RunStatus status = RunStatus.PENDING;
    private int stepCount;
    private int totalTokens;
    private int promptTokens;
    private int completionTokens;
    private List<Map<String, String>> messages = new ArrayList<>();
    private List<String> selectedTools = new ArrayList<>();
    private Map<String, Object> routingMetrics = new LinkedHashMap<>();
    private Map<String, Object> runConfig = new LinkedHashMap<>();
    private List<ToolExecutionResult> toolObservations = new ArrayList<>();
    private List<IncidentMemory> recalledMemories = new ArrayList<>();
    private ApprovalRequest pendingApproval;
    private List<ApprovalRequest> approvalHistory = new ArrayList<>();
    private CheckpointRecord latestCheckpoint;
    private String finalReport;
    private String errorMessage;
    private String recoveryStatus = "NOT_APPLICABLE";
    private Map<String, Object> recoveryEvidence = new LinkedHashMap<>();
    private Instant createdAt = Instant.now();
    private Instant updatedAt = Instant.now();

    public GraphState() {
    }

    public GraphState(String runId, String incidentId, String serviceName, String alertMessage) {
        this.runId = runId;
        this.incidentId = incidentId;
        this.serviceName = serviceName;
        this.alertMessage = alertMessage;
        this.status = RunStatus.PENDING;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    public synchronized void addMessage(String role, String content) {
        Map<String, String> entry = new LinkedHashMap<>();
        entry.put("role", role);
        entry.put("content", content);
        this.messages.add(entry);
        this.updatedAt = Instant.now();
    }

    public synchronized void addObservation(ToolExecutionResult result) {
        this.toolObservations.add(result);
        this.updatedAt = Instant.now();
    }

    public synchronized void addApprovalHistory(ApprovalRequest request) {
        this.approvalHistory.add(request);
        this.updatedAt = Instant.now();
    }

    public synchronized void addTokens(int prompt, int completion) {
        this.promptTokens += prompt;
        this.completionTokens += completion;
        this.totalTokens = this.promptTokens + this.completionTokens;
        this.updatedAt = Instant.now();
    }

    public synchronized int incrementStep() {
        this.stepCount++;
        this.updatedAt = Instant.now();
        return this.stepCount;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getIncidentId() {
        return incidentId;
    }

    public void setIncidentId(String incidentId) {
        this.incidentId = incidentId;
    }

    public String getServiceName() {
        return serviceName;
    }

    public void setServiceName(String serviceName) {
        this.serviceName = serviceName;
    }

    public String getAlertMessage() {
        return alertMessage;
    }

    public void setAlertMessage(String alertMessage) {
        this.alertMessage = alertMessage;
    }

    public RunStatus getStatus() {
        return status;
    }

    public void setStatus(RunStatus status) {
        this.status = status;
        this.updatedAt = Instant.now();
    }

    public int getStepCount() {
        return stepCount;
    }

    public void setStepCount(int stepCount) {
        this.stepCount = stepCount;
    }

    public int getTotalTokens() {
        return totalTokens;
    }

    public void setTotalTokens(int totalTokens) {
        this.totalTokens = totalTokens;
    }

    public int getPromptTokens() {
        return promptTokens;
    }

    public void setPromptTokens(int promptTokens) {
        this.promptTokens = promptTokens;
    }

    public int getCompletionTokens() {
        return completionTokens;
    }

    public void setCompletionTokens(int completionTokens) {
        this.completionTokens = completionTokens;
    }

    public List<Map<String, String>> getMessages() {
        return Collections.unmodifiableList(messages);
    }

    public void setMessages(List<Map<String, String>> messages) {
        this.messages = new ArrayList<>(messages);
    }

    public List<String> getSelectedTools() {
        return Collections.unmodifiableList(selectedTools);
    }

    public void setSelectedTools(List<String> selectedTools) {
        this.selectedTools = new ArrayList<>(selectedTools);
    }

    public Map<String, Object> getRoutingMetrics() {
        return Collections.unmodifiableMap(routingMetrics);
    }

    public void setRoutingMetrics(Map<String, Object> routingMetrics) {
        this.routingMetrics = routingMetrics == null ? new LinkedHashMap<>() : new LinkedHashMap<>(routingMetrics);
        this.updatedAt = Instant.now();
    }

    public Map<String, Object> getRunConfig() {
        return Collections.unmodifiableMap(runConfig);
    }

    public void setRunConfig(Map<String, Object> runConfig) {
        this.runConfig = runConfig == null ? new LinkedHashMap<>() : new LinkedHashMap<>(runConfig);
        this.updatedAt = Instant.now();
    }

    public List<ToolExecutionResult> getToolObservations() {
        return Collections.unmodifiableList(toolObservations);
    }

    public void setToolObservations(List<ToolExecutionResult> toolObservations) {
        this.toolObservations = new ArrayList<>(toolObservations);
    }

    public List<IncidentMemory> getRecalledMemories() {
        return Collections.unmodifiableList(recalledMemories);
    }

    public void setRecalledMemories(List<IncidentMemory> recalledMemories) {
        this.recalledMemories = recalledMemories == null ? new ArrayList<>() : new ArrayList<>(recalledMemories);
        this.updatedAt = Instant.now();
    }

    public ApprovalRequest getPendingApproval() {
        return pendingApproval;
    }

    public void setPendingApproval(ApprovalRequest pendingApproval) {
        this.pendingApproval = pendingApproval;
        this.updatedAt = Instant.now();
    }

    public List<ApprovalRequest> getApprovalHistory() {
        return Collections.unmodifiableList(approvalHistory);
    }

    public void setApprovalHistory(List<ApprovalRequest> approvalHistory) {
        this.approvalHistory = approvalHistory == null ? new ArrayList<>() : new ArrayList<>(approvalHistory);
    }

    public CheckpointRecord getLatestCheckpoint() {
        return latestCheckpoint;
    }

    public void setLatestCheckpoint(CheckpointRecord latestCheckpoint) {
        this.latestCheckpoint = latestCheckpoint;
        this.updatedAt = Instant.now();
    }

    public String getFinalReport() {
        return finalReport;
    }

    public void setFinalReport(String finalReport) {
        this.finalReport = finalReport;
        this.updatedAt = Instant.now();
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
        this.updatedAt = Instant.now();
    }

    public String getRecoveryStatus() {
        return recoveryStatus;
    }

    public void setRecoveryStatus(String recoveryStatus) {
        this.recoveryStatus = recoveryStatus == null ? "NOT_APPLICABLE" : recoveryStatus;
        this.updatedAt = Instant.now();
    }

    public Map<String, Object> getRecoveryEvidence() {
        return Collections.unmodifiableMap(recoveryEvidence);
    }

    public void setRecoveryEvidence(Map<String, Object> recoveryEvidence) {
        this.recoveryEvidence = recoveryEvidence == null ? new LinkedHashMap<>() : new LinkedHashMap<>(recoveryEvidence);
        this.updatedAt = Instant.now();
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
