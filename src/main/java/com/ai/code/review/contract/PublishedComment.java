package com.ai.code.review.contract;

/**
 * A single published line comment, keyed by provider finding key.
 */
public record PublishedComment(
    String repositoryId,
    int mergeRequestId,
    String sourceSha,
    String findingKey,
    String kind,
    String discussionId,
    String noteId
) {}
