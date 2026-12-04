package com.ai.code.review.contract;

import java.util.List;

/**
 * Provider-neutral review context assembled for a single merge request:
 * changed files, diff blocks, surrounding context windows, related files, the
 * dependency graph and the source workspace they were read from.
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
