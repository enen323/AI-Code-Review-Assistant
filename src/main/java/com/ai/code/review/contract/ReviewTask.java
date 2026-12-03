package com.ai.code.review.contract;

/**
 * Provider-neutral merge request review task.
 */
public record ReviewTask(
    String provider,
    String repositoryId,
    String repositoryPath,
    int mergeRequestId,
    String title,
    String description,
    String sourceBranch,
    String targetBranch,
    String sourceSha,
    String targetSha,
    TriggerEvent triggerEvent
) {
    public String prId() {
        return repositoryPath + "#" + mergeRequestId;
    }
}
