package com.ai.code.review.contract;

import java.util.Set;

/**
 * Structured dependency graph of a source workspace.
 */
public record DependencyGraph(
    Set<String> nodes,
    Set<DependencyEdge> edges
) {}
