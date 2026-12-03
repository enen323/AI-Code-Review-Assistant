package com.ai.code.review.contract;

/**
 * A single directed dependency between two source files.
 */
public record DependencyEdge(
    String source,
    String target,
    DependencyEdgeType type
) {}
