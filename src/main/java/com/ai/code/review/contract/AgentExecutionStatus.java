package com.ai.code.review.contract;

/**
 * Per-agent outcome of one orchestration run.
 *
 * {@code status} is {@code "SUCCESS"} or {@code "FAILED"}; failures carry the
 * exception message (or contract violation) instead of a sentinel finding.
 */
public record AgentExecutionStatus(
    String agentId,
    String status,
    String diagnostic
) {}
