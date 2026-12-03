package com.ai.code.review.contract;

/**
 * Outcome of a static-analysis tool run.
 */
public enum ToolExecutionStatus {
    SUCCESS,
    PARTIAL,
    FAILED,
    UNSUPPORTED,
    SANDBOX_UNAVAILABLE
}
