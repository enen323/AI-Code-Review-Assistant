package com.ai.code.review.contract;

/**
 * A single normalized static-analysis finding.
 */
public record ToolFinding(
    String tool,
    String ruleId,
    ReviewSeverity severity,
    String category,
    String filePath,
    int lineStart,
    int lineEnd,
    String message
) {}
