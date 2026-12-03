package com.ai.code.review.contract;

import java.util.function.Supplier;

/**
 * Port for persisting and claiming review event state per source SHA.
 */
public interface ReviewEventStore {

    boolean claim(String repositoryId, int mergeRequestId, String sourceSha, Supplier<String> currentHeadSupplier);

    void markSucceeded(String repositoryId, int mergeRequestId, String sourceSha, Long summaryCommentId, String diagnostic);

    void markFailed(String repositoryId, int mergeRequestId, String sourceSha, String diagnostic);

    void markStale(String repositoryId, int mergeRequestId, String sourceSha);
}
