package com.ai.code.review.contract;

/**
 * A single review finding produced by an agent or static analysis tool.
 *
 * Line numbers are split into old/new ranges with a {@link PositionType}
 * so publishers can map findings to merge-request diff positions.
 */
public record ReviewResult(
    String agentId,
    ReviewSeverity severity,
    String category,
    String filePath,
    PositionType positionType,
    int oldLineStart,
    int oldLineEnd,
    int newLineStart,
    int newLineEnd,
    String title,
    String description,
    String suggestion
) {
    /** Effective start line: prefer the new-line range, fall back to old-line. */
    public int lineStart() {
        return newLineStart > 0 ? newLineStart : oldLineStart;
    }

    /** Effective end line: prefer the new-line range, fall back to old-line. */
    public int lineEnd() {
        return newLineEnd > 0 ? newLineEnd : oldLineEnd;
    }

    /**
     * Temporary compatibility constructor; removed in Task 7 once agents migrate.
     * Maps legacy line numbers onto a {@link PositionType#NEW} finding.
     */
    public ReviewResult(
            String agentId,
            ReviewSeverity severity,
            String category,
            String filePath,
            int lineStart,
            int lineEnd,
            String title,
            String description,
            String suggestion) {
        this(agentId, severity, category, filePath, PositionType.NEW, 0, 0,
                lineStart, lineEnd, title, description, suggestion);
    }
}
