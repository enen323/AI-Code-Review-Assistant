package com.ai.code.review.contract;

/**
 * Lifecycle state of a review event.
 */
public enum ReviewEventState {
    IN_PROGRESS,
    SUCCEEDED,
    FAILED,
    STALE
}
