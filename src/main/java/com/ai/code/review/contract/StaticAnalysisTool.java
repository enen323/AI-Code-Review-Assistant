package com.ai.code.review.contract;

/**
 * Port for a static-analysis tool over a source workspace.
 */
public interface StaticAnalysisTool {

    ToolExecutionResult analyze(SourceWorkspace workspace);
}
