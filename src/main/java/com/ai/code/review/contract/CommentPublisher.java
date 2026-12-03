package com.ai.code.review.contract;

/**
 * Port for publishing an aggregated review report.
 */
public interface CommentPublisher {

    CommentPublication publish(ReviewTask task, AggregatedReport report, String markdown);
}
