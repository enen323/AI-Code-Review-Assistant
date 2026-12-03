package com.ai.code.review.contract;

import java.util.List;

/**
 * Validated findings plus one execution status per dispatched agent.
 */
public record OrchestrationResult(
    List<ReviewResult> results,
    List<AgentExecutionStatus> statuses
) {}
