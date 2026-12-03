package com.ai.code.review.contract;

import java.util.List;

/**
 * Result of publishing a review: the summary comment plus any line comments.
 */
public record CommentPublication(
    Long summaryCommentId,
    List<PublishedComment> lineComments
) {}
