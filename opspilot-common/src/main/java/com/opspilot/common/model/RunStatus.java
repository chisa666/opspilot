package com.opspilot.common.model;

/**
 * Lifecycle state of an Agent diagnosis run.
 */
public enum RunStatus {
    PENDING,
    RUNNING,
    WAITING_APPROVAL,
    COMPLETED,
    FAILED,
    CANCELLED
}
