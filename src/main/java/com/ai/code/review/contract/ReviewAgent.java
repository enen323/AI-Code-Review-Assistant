package com.ai.code.review.contract;

import java.util.List;

/**
 * Base interface for all review agents.
 *
 * Task 1 preserves the existing {@code review(CodeContext)} signature;
 * Task 7 migrates every implementation to {@code review(ReviewInput)}.
 */
@FunctionalInterface
public interface ReviewAgent {

    /**
     * Reviews the given code context and returns review results.
     *
     * @param context the code context to review
     * @return list of review results (may be empty)
     */
    List<ReviewResult> review(CodeContext context);

    /**
     * Returns the type identifier for this agent.
     *
     * @return agent type name (defaults to the class simple name)
     */
    default String getAgentType() {
        return this.getClass().getSimpleName();
    }
}
