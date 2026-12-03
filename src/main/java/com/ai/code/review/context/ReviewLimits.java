package com.ai.code.review.context;

import java.time.Duration;

/**
 * Resource limits for a review, owned by the {@code context} module so that no
 * core module needs to import {@code bootstrap}. Bound from {@code review.*}
 * configuration in {@code bootstrap.config.ReviewProperties}.
 */
public record ReviewLimits(
        long maxArchiveBytes,
        int maxArchiveEntries,
        long maxFileBytes,
        int contextLinesBefore,
        int contextLinesAfter,
        int maxRelatedFiles,
        int maxGraphNodes,
        int maxGraphEdges,
        Duration toolTimeout,
        int maxConcurrency
) {

    public static final long DEFAULT_MAX_ARCHIVE_BYTES = 64L * 1024 * 1024;
    public static final int DEFAULT_MAX_ARCHIVE_ENTRIES = 10_000;
    public static final long DEFAULT_MAX_FILE_BYTES = 2L * 1024 * 1024;
    public static final int DEFAULT_CONTEXT_LINES_BEFORE = 10;
    public static final int DEFAULT_CONTEXT_LINES_AFTER = 10;
    public static final int DEFAULT_MAX_RELATED_FILES = 20;
    public static final int DEFAULT_MAX_GRAPH_NODES = 500;
    public static final int DEFAULT_MAX_GRAPH_EDGES = 2_000;
    public static final Duration DEFAULT_TOOL_TIMEOUT = Duration.ofMinutes(10);
    public static final int DEFAULT_MAX_CONCURRENCY = 4;

    public static ReviewLimits defaults() {
        return new ReviewLimits(
                DEFAULT_MAX_ARCHIVE_BYTES,
                DEFAULT_MAX_ARCHIVE_ENTRIES,
                DEFAULT_MAX_FILE_BYTES,
                DEFAULT_CONTEXT_LINES_BEFORE,
                DEFAULT_CONTEXT_LINES_AFTER,
                DEFAULT_MAX_RELATED_FILES,
                DEFAULT_MAX_GRAPH_NODES,
                DEFAULT_MAX_GRAPH_EDGES,
                DEFAULT_TOOL_TIMEOUT,
                DEFAULT_MAX_CONCURRENCY);
    }
}
