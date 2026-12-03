package com.ai.code.review.contract;

/**
 * Plain immutable wrapper for a {@link ReviewTask}.
 * Published when a valid provider webhook request is received.
 */
public class ReviewTaskEvent {

    private final ReviewTask reviewTask;

    public ReviewTaskEvent(ReviewTask reviewTask) {
        this.reviewTask = reviewTask;
    }

    public ReviewTask getReviewTask() {
        return reviewTask;
    }
}
