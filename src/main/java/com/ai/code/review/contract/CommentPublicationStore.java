package com.ai.code.review.contract;

import java.util.List;

/**
 * Port for persisting published comments for idempotent publishing.
 */
public interface CommentPublicationStore {

    List<PublishedComment> findPublished(String repositoryId, int mergeRequestId, String sourceSha);

    void markPublished(PublishedComment comment);
}
