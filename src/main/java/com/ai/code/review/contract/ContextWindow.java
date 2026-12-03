package com.ai.code.review.contract;

import java.util.List;

/**
 * A surrounding code context window for a changed region.
 */
public record ContextWindow(
    String filePath,
    int startLine,
    int endLine,
    List<String> lines,
    boolean truncated
) {}
