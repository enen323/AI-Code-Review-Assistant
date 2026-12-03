package com.ai.code.review.contract;

/**
 * Input passed to a review agent: context plus normalized static analysis.
 */
public record ReviewInput(
    CodeContext context,
    StaticAnalysisReport staticAnalysis
) {}
