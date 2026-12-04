package com.ai.code.review.application;

import com.ai.code.review.contract.AgentExecutionStatus;
import com.ai.code.review.contract.AggregatedReport;

import java.util.List;

/**
 * Outcome of one review pipeline execution.
 *
 * {@code report} is null when no review was produced (claim rejected or the
 * pipeline failed before aggregation). Agent statuses and diagnostics are
 * always returned so an all-findings-rejected run is distinguishable from a
 * clean run.
 */
public record ReviewExecutionResult(
    AggregatedReport report,
    List<AgentExecutionStatus> agentStatuses,
    List<String> diagnostics
) {}
