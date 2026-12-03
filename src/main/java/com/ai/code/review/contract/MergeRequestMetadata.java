package com.ai.code.review.contract;

/**
 * Provider-neutral merge request metadata.
 */
public record MergeRequestMetadata(
    String provider,
    String repositoryId,
    String repositoryPath,
    int mergeRequestId,
    String title,
    String description,
    String sourceBranch,
    String targetBranch,
    String sourceSha,
    String targetSha
) {}
