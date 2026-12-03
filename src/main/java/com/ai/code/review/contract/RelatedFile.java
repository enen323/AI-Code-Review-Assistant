package com.ai.code.review.contract;

/**
 * A related file collected for a changed file, with its content or truncation marker.
 */
public record RelatedFile(
    String filePath,
    DependencyEdgeType relation,
    String content,
    boolean truncated
) {}
