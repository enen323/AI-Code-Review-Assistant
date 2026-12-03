package com.ai.code.review.contract;

import java.util.List;

/**
 * Provider-neutral review context assembled for a single merge request.
 *
 * Real population of {@code contextWindows}, {@code relatedFiles},
 * {@code dependencyGraph} and {@code sourceWorkspace} lands in Task 5
 * (F-04); Task 1 only moves the record shape.
 */
public record CodeContext(
    String prId,
    List<ChangedFile> changedFiles,
    List<DiffBlock> diffBlocks,
    List<ContextWindow> contextWindows,
    List<RelatedFile> relatedFiles,
    DependencyGraph dependencyGraph,
    SourceWorkspace sourceWorkspace,
    boolean astSupported,
    List<String> diagnostics
) {}
