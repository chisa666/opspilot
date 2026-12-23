package com.opspilot.core.llm;

/**
 * Simple role-content message passed to an LlmClient.
 */
public record LlmMessage(String role, String content) {
}
