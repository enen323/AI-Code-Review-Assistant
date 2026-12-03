package com.ai.code.review.contract;

/**
 * A single parsed diff line with old/new line numbers.
 */
public record DiffLine(
    LineType type,
    int oldLineNumber,
    int newLineNumber,
    String content
) {}
