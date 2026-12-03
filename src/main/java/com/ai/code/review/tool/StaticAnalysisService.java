package com.ai.code.review.tool;

import com.ai.code.review.contract.BuildSystem;
import com.ai.code.review.contract.SourceWorkspace;
import com.ai.code.review.contract.StaticAnalysisTool;
import com.ai.code.review.contract.ToolExecutionResult;
import com.ai.code.review.contract.ToolExecutionStatus;

import java.time.Duration;
import java.util.List;

/**
 * Real F-07 static analysis: one sandboxed Maven run per source workspace, never
 * host execution and never a regex fallback.
 */
public class StaticAnalysisService implements StaticAnalysisTool {

    private final DockerSandbox sandbox;
    private final MavenStaticAnalysisRunner runner;

    public StaticAnalysisService(DockerSandbox sandbox, MavenStaticAnalysisRunner runner) {
        this.sandbox = sandbox;
        this.runner = runner;
    }

    @Override
    public ToolExecutionResult analyze(SourceWorkspace workspace) {
        long startedAt = System.nanoTime();
        if (workspace == null || workspace.buildSystem() != BuildSystem.MAVEN) {
            return new ToolExecutionResult(ToolExecutionStatus.UNSUPPORTED, List.of(),
                    List.of("unsupported build system: "
                            + (workspace == null ? "none" : workspace.buildSystem())),
                    elapsed(startedAt));
        }
        if (!sandbox.isAvailable()) {
            return new ToolExecutionResult(ToolExecutionStatus.SANDBOX_UNAVAILABLE, List.of(),
                    List.of("docker is not available; static analysis never falls back to host execution"),
                    elapsed(startedAt));
        }
        if (!sandbox.hasImage()) {
            return new ToolExecutionResult(ToolExecutionStatus.SANDBOX_UNAVAILABLE, List.of(),
                    List.of("sandbox image " + sandbox.image() + " is not available; build it with: docker build -t "
                            + sandbox.image() + " sandbox/"),
                    elapsed(startedAt));
        }
        try {
            return runner.runMavenAnalysis(workspace);
        } catch (SandboxUnavailableException e) {
            return new ToolExecutionResult(ToolExecutionStatus.SANDBOX_UNAVAILABLE, List.of(),
                    List.of(e.getMessage()), elapsed(startedAt));
        } catch (RuntimeException e) {
            return new ToolExecutionResult(ToolExecutionStatus.FAILED, List.of(),
                    List.of("static analysis failed unexpectedly: " + e), elapsed(startedAt));
        }
    }

    private static Duration elapsed(long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt);
    }
}
