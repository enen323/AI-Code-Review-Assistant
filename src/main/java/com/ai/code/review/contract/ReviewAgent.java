package com.ai.code.review.contract;

import java.util.List;

/**
 * Base interface for all review agents.
 *
 * Every agent receives the same {@link ReviewInput} (context plus normalized
 * static analysis) so provider details and tool output never leak into an
 * individual agent's trust model.
 */
@FunctionalInterface
public interface ReviewAgent {

    /**
     * Reviews the given input and returns validated review results.
     *
     * @param input context plus normalized static-analysis report
     * @return list of review results (may be empty, never null)
     */
    List<ReviewResult> review(ReviewInput input);

    /**
     * Returns the type identifier for this agent.
     *
     * @return agent type name (defaults to the class simple name)
     */
    default String getAgentType() {
        return this.getClass().getSimpleName();
    }
}
