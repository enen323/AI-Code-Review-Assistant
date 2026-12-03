package com.ai.code.review.contract;

/**
 * Type of a dependency edge in a {@link DependencyGraph}.
 */
public enum DependencyEdgeType {
    IMPORT,
    SAME_PACKAGE,
    EXPLICIT
}
