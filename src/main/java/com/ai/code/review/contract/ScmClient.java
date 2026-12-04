package com.ai.code.review.contract;

import java.util.List;
import java.util.Optional;

/**
 * Provider-neutral SCM port.
 *
 * Implementations live in the {@code scm} module and must not leak SDK types.
 */
public interface ScmClient {

    MergeRequestMetadata getMergeRequest(String repositoryId, int mergeRequestId);

    List<ChangedFile> getMergeRequestFiles(String repositoryId, int mergeRequestId, String sourceSha, String targetSha);

    byte[] downloadArchive(String repositoryId, String sha);

    String getFileContent(String repositoryId, String sha, String filePath);

    Long publishSummaryComment(String repositoryId, int mergeRequestId, String body, Long existingCommentId, String marker);

    PublishedComment publishLineComment(String repositoryId, int mergeRequestId, LineComment comment, String marker);

    Optional<PublishedComment> findCommentByMarker(String repositoryId, int mergeRequestId, String marker);
}
