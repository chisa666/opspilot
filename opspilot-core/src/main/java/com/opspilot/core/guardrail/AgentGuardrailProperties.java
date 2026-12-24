package com.opspilot.core.guardrail;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Configurable circuit-breaker and retry budgets protecting Agent executions.
 */
@Component
@ConfigurationProperties(prefix = "opspilot.guardrail")
public class AgentGuardrailProperties {
    private int maxSteps = 12;
    private int maxTotalTokens = 64000;
    private int maxConsecutiveToolFailures = 3;
    private int maxLlmRetries = 2;

    public int getMaxSteps() {
        return maxSteps;
    }

    public void setMaxSteps(int maxSteps) {
        this.maxSteps = maxSteps;
    }

    public int getMaxTotalTokens() {
        return maxTotalTokens;
    }

    public void setMaxTotalTokens(int maxTotalTokens) {
        this.maxTotalTokens = maxTotalTokens;
    }

    public int getMaxConsecutiveToolFailures() {
        return maxConsecutiveToolFailures;
    }

    public void setMaxConsecutiveToolFailures(int maxConsecutiveToolFailures) {
        this.maxConsecutiveToolFailures = maxConsecutiveToolFailures;
    }

    public int getMaxLlmRetries() {
        return maxLlmRetries;
    }

    public void setMaxLlmRetries(int maxLlmRetries) {
        this.maxLlmRetries = maxLlmRetries;
    }
}
