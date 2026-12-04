package com.ai.code.review.agent.architecture;

import com.ai.code.review.agent.PromptContext;
import com.ai.code.review.agent.ReviewResultValidator;
import com.ai.code.review.agent.ValidationResult;
import com.ai.code.review.contract.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Architecture review agent that analyzes code changes for architectural issues.
 *
 * Uses Spring AI ChatClient with an architecture expert system prompt to identify
 * issues such as layering violations, circular dependencies, missing abstractions,
 * package cohesion problems, API design issues, coupling and cohesion problems,
 * SRP violations, and technology compatibility issues. The real dependency graph
 * and a short static-analysis summary are injected as prompt context.
 */
@Component
public class ArchitectureAgent implements ReviewAgent {

    private static final Logger log = LoggerFactory.getLogger(ArchitectureAgent.class);
    private static final int MAX_DIAGNOSTICS = 5;

    private final ChatClient chatClient;
    private final PromptContext promptContext;
    private final ReviewResultValidator validator = new ReviewResultValidator();

    public ArchitectureAgent(ChatClient chatClient, PromptContext promptContext) {
        this.chatClient = chatClient;
        this.promptContext = promptContext;
    }

    @Override
    public String getAgentType() {
        return "architecture";
    }

    @Override
    public List<ReviewResult> review(ReviewInput input) {
        CodeContext context = input.context();
        log.debug("ArchitectureAgent reviewing PR: {}", context.prId());

        List<ReviewResult> results = new ArrayList<>();
        for (ReviewResult candidate : callLlmForReview(input)) {
            ValidationResult validation = validator.validate(candidate, context.changedFiles());
            if (validation.valid()) {
                results.add(validation.normalized());
            } else {
                log.warn("ArchitectureAgent dropped finding for PR {}: {}",
                        context.prId(), validation.rejectionReason());
            }
        }
        return results;
    }

    /**
     * Calls the LLM and returns its raw findings. Path and line trust is applied
     * by {@link #review(ReviewInput)} through the shared validator.
     */
    private List<ReviewResult> callLlmForReview(ReviewInput input) {
        var outputConverter = new BeanOutputConverter<>(ReviewResultList.class);

        String responseContent = chatClient.prompt()
                .system(spec -> spec.text(buildSystemPrompt()))
                .user(spec -> spec.text(buildUserPrompt(input) + "\n\n" + outputConverter.getFormat()))
                .call()
                .content();

        ReviewResultList resultList = outputConverter.convert(responseContent);
        if (resultList == null || resultList.results() == null) {
            return List.of();
        }

        List<ReviewResult> candidates = new ArrayList<>(resultList.results().size());
        for (ReviewResult result : resultList.results()) {
            if (result == null) {
                continue;
            }
            candidates.add(new ReviewResult(
                    getAgentType(),
                    result.severity(),
                    result.category(),
                    result.filePath(),
                    result.positionType(),
                    result.oldLineStart(),
                    result.oldLineEnd(),
                    result.newLineStart(),
                    result.newLineEnd(),
                    result.title(),
                    result.description(),
                    result.suggestion()));
        }
        return candidates;
    }

    private String buildSystemPrompt() {
        return """
                You are a software architect with deep expertise in system design and architecture.
                Your role is to analyze code changes for architectural issues and design problems.

                Focus on these architecture categories:
                - Layering Violations: Controller or UI layer calling repository/data layer directly
                - Circular Dependencies: Packages or modules that depend on each other
                - Missing Abstractions: Direct implementation dependencies where interfaces should be used
                - Leaky Abstractions: Internal implementation details exposed through public API
                - Package Cohesion Violations: Classes that don't belong together in the same package
                - API Design Issues: Non-RESTful endpoints, inconsistent naming, improper HTTP method usage
                - Coupling and Cohesion Analysis: Tight coupling between modules, low cohesion within modules
                - Single Responsibility Principle Violations: Classes or methods doing too many things
                - Technology Compatibility: Mixing incompatible frameworks or library versions

                For ALL architecture issues you identify, return a list of structured results.
                Each result must include the affected file path (from the diff), a positionType
                (NEW, OLD, or FILE), the matching line numbers, a clear title, detailed description,
                and a specific remediation suggestion.
                Focus on real issues present in the actual code changes shown below.
                Only report issues for files that are explicitly listed in the changed files.
                Do NOT report issues for files that don't appear in the code changes.
                """;
    }

    private String buildUserPrompt(ReviewInput input) {
        CodeContext context = input.context();
        StringBuilder sb = new StringBuilder();
        sb.append("Review the following merge request for architecture issues.\n");
        sb.append("Merge request: ").append(context.prId()).append("\n\n");

        if (context.changedFiles() != null && !context.changedFiles().isEmpty()) {
            sb.append("## Changed Files\n");
            for (ChangedFile file : context.changedFiles()) {
                sb.append("- ").append(file.filePath())
                        .append(" (").append(file.changeType()).append(")")
                        .append(" [+").append(file.additions()).append(", -").append(file.deletions()).append("]\n");
            }
            sb.append("\n");
        } else {
            sb.append("**No changed files available.** Diff may be empty or SCM API unreachable.\n\n");
        }

        if (context.diffBlocks() != null && !context.diffBlocks().isEmpty()) {
            sb.append("## Code Changes (Diff)\n");
            for (DiffBlock block : context.diffBlocks()) {
                sb.append("### File: ").append(block.filePath()).append("\n");
                sb.append("```\n");
                sb.append(block.header()).append("\n");
                for (DiffLine line : block.lines()) {
                    sb.append(line.content()).append("\n");
                }
                sb.append("```\n\n");
            }
        }

        sb.append(promptContext.surroundingCode(context));
        sb.append(promptContext.relatedFiles(context));

        if (context.dependencyGraph() != null) {
            sb.append("## Dependency Graph\n");
            sb.append(context.dependencyGraph()).append("\n\n");
        }

        appendStaticAnalysisSummary(sb, input);
        return sb.toString();
    }

    private void appendStaticAnalysisSummary(StringBuilder sb, ReviewInput input) {
        StaticAnalysisReport report = input.staticAnalysis();
        if (report == null) {
            return;
        }
        sb.append("## Static Analysis Summary\n");
        sb.append("- status: ").append(report.status()).append("\n");
        sb.append("- findings: ").append(report.findings() == null ? 0 : report.findings().size()).append("\n");
        List<String> diagnostics = report.diagnostics();
        if (diagnostics != null && !diagnostics.isEmpty()) {
            sb.append("- tool diagnostics:\n");
            int bounded = Math.min(diagnostics.size(), MAX_DIAGNOSTICS);
            for (int i = 0; i < bounded; i++) {
                sb.append("  - ").append(diagnostics.get(i)).append("\n");
            }
        }
        sb.append("\n");
    }
}
