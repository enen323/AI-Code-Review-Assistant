package com.ai.code.review.contract;

import java.time.Duration;
import java.util.List;

/**
 * Normalized static-analysis report injected into agent review input.
 */
public record StaticAnalysisReport(
    ToolExecutionStatus status,
    List<ToolFinding> findings,
    List<String> diagnostics,
    Duration duration
) {}
