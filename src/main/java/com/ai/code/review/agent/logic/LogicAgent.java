package com.ai.code.review.agent.logic;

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
 * Logic review agent that analyzes code changes for logic errors and bugs.
 *
 * Uses Spring AI ChatClient with a senior developer system prompt focused on
 * bug detection to identify issues such as null pointer risks, off-by-one errors,
 * race conditions, incorrect exception handling, resource leaks, incorrect
 * conditional logic, and infinite loops.
 */
@Component
public class LogicAgent implements ReviewAgent {

    private static final Logger log = LoggerFactory.getLogger(LogicAgent.class);

    private final ChatClient chatClient;
    private final PromptContext promptContext;
    private final ReviewResultValidator validator = new ReviewResultValidator();

    public LogicAgent(ChatClient chatClient, PromptContext promptContext) {
        this.chatClient = chatClient;
        this.promptContext = promptContext;
    }

    @Override
    public String getAgentType() {
        return "logic";
    }

    @Override
    public List<ReviewResult> review(ReviewInput input) {
        CodeContext context = input.context();
        log.debug("LogicAgent reviewing PR: {}", context.prId());

        List<ReviewResult> results = new ArrayList<>();
        for (ReviewResult candidate : callLlmForReview(input)) {
            ValidationResult validation = validator.validate(candidate, context.changedFiles());
            if (validation.valid()) {
                results.add(validation.normalized());
            } else {
                log.warn("LogicAgent dropped finding for PR {}: {}",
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
                .user(spec -> spec.text(buildUserPrompt(input.context()) + "\n\n" + outputConverter.getFormat()))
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
                You are a senior software engineer with deep expertise in code review and bug detection.
                Your role is to analyze code changes and identify logic errors and potential bugs.

                Focus on these bug categories:
                - Null Pointer Risks: Dereferencing objects without null checks
                - Off-by-One Errors: Incorrect loop bounds or array indices
                - Race Conditions: Shared mutable state without proper synchronization
                - Incorrect Exception Handling: Swallowing exceptions, overly broad catches
                - Resource Leaks: Unclosed streams, connections, or other resources
                - Incorrect Conditional Logic: Wrong operators, missing cases, tautologies
                - Infinite Loops: Loop conditions that never terminate
                - Data Integrity Issues: Incorrect data transformations or type conversions
                - Concurrency Bugs: Deadlocks, livelocks, thread safety violations
                - API Misuse: Incorrect method signatures, wrong parameter ordering
                - Java Compile-time Errors: Returning value in void method, missing return statements,
                  unreachable code, type mismatch, unhandled checked exceptions

                For ALL bugs you identify, return a list of structured results.
                Each result must include the affected file path (from the diff), a positionType
                (NEW, OLD, or FILE), the matching line numbers, a clear title, detailed description
                including how it manifests, and a specific code-level remediation suggestion.
                Focus on real issues present in the actual code changes. Only report issues for
                files explicitly listed in the changed files.
                Do NOT report issues for files that don't appear in the code changes.
                """;
    }

    private String buildUserPrompt(CodeContext context) {
        StringBuilder sb = new StringBuilder();
        sb.append("Review the following merge request for logic errors and bugs.\n");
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
            sb.append("## Dependency Context\n");
            sb.append(context.dependencyGraph()).append("\n");
        }

        return sb.toString();
    }
}
