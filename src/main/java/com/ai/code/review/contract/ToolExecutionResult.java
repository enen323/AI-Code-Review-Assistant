package com.ai.code.review.contract;

import java.time.Duration;
import java.util.List;

/**
 * Normalized result of a static-analysis tool run.
 */
public record ToolExecutionResult(
    ToolExecutionStatus status,
    List<ToolFinding> findings,
    List<String> diagnostics,
    Duration duration
) {}
