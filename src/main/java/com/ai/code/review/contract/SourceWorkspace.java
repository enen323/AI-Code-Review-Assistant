package com.ai.code.review.contract;

import java.nio.file.Path;
import java.util.List;

/**
 * An isolated source workspace snapshot for a single merge request.
 */
public record SourceWorkspace(
    Path rootPath,
    String sourceSha,
    String targetSha,
    BuildSystem buildSystem,
    List<String> files
) {}
