package com.ai.code.review.agent;

import com.ai.code.review.contract.ReviewResult;

/**
 * Outcome of validating one LLM-produced finding: either a normalized copy or
 * a specific rejection reason. Never both.
 */
public record ValidationResult(ReviewResult normalized, String rejectionReason) {

    public static ValidationResult accepted(ReviewResult normalized) {
        return new ValidationResult(normalized, null);
    }

    public static ValidationResult rejected(String reason) {
        return new ValidationResult(null, reason);
    }

    public boolean valid() {
        return normalized != null;
    }
}
