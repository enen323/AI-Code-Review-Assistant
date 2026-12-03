package com.ai.code.review.contract;

/**
 * Provider-neutral merge request review task.
 *
 * The 12th component {@code diffUrl} is a temporary GitHub legacy field:
 * it keeps the existing GitHub-driven {@code ContextBuilder} compiling until
 * Task 5 rewrites context building around {@link ScmClient}. Do not build new
 * logic on it.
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
    TriggerEvent triggerEvent,
    String diffUrl
) {
    public String prId() {
        return repositoryPath + "#" + mergeRequestId;
    }
}
