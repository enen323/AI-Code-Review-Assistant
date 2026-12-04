package com.ai.code.review.agent.codestyle;

import com.ai.code.review.agent.PromptContext;
import com.ai.code.review.agent.ReviewResultValidator;
import com.ai.code.review.agent.StaticFindingSelector;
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
 * Code style review agent that analyzes code changes for style and formatting issues.
 *
 * Uses Spring AI ChatClient with a code style expert system prompt to identify
 * issues such as naming convention violations, formatting inconsistencies,
 * dead code, unused imports, overly complex methods, and deviation from Java
 * best practices. Checkstyle findings on changed files are injected as prompt
 * context.
 */
@Component
public class CodeStyleAgent implements ReviewAgent {

    private static final Logger log = LoggerFactory.getLogger(CodeStyleAgent.class);
    private static final int MAX_MESSAGE_LENGTH = 300;

    private final ChatClient chatClient;
    private final StaticFindingSelector staticFindingSelector;
    private final PromptContext promptContext;
    private final ReviewResultValidator validator = new ReviewResultValidator();

    public CodeStyleAgent(ChatClient chatClient, StaticFindingSelector staticFindingSelector,
                          PromptContext promptContext) {
        this.chatClient = chatClient;
        this.staticFindingSelector = staticFindingSelector;
        this.promptContext = promptContext;
    }

    @Override
    public String getAgentType() {
        return "code-style";
    }

    @Override
    public List<ReviewResult> review(ReviewInput input) {
        CodeContext context = input.context();
        log.debug("CodeStyleAgent reviewing PR: {}", context.prId());

        List<ReviewResult> results = new ArrayList<>();
        for (ReviewResult candidate : callLlmForReview(input)) {
            ValidationResult validation = validator.validate(candidate, context.changedFiles());
            if (validation.valid()) {
                results.add(validation.normalized());
            } else {
                log.warn("CodeStyleAgent dropped finding for PR {}: {}",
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
                You are a senior software engineer specializing in code quality and style.
                Your role is to analyze code changes for style issues and adherence to Java best practices.

                Focus on these code style categories:
                - Naming Conventions: camelCase for variables/methods, PascalCase for classes, UPPER_SNAKE for constants
                - Code Formatting: inconsistent indentation, brace placement, excessive line length
                - Design Patterns: over-engineering (unnecessary patterns), missing patterns where appropriate
                - Dead Code: unused imports, unused variables, unused methods, unreachable code
                - Method Length / Complexity: overly long methods, excessive cyclomatic complexity
                - Java Best Practices: use records vs classes where appropriate, proper Optional usage,
                  prefer interfaces over abstract classes, favor composition over inheritance
                - Error Prone Patterns: switch fallthrough without comment, empty return statements,
                  returning null instead of Optional, mutable collections exposure

                For ALL code style issues you identify, return a list of structured results.
                Each result must include the affected file path (from the diff), a positionType
                (NEW, OLD, or FILE), the matching line numbers, a clear title, detailed description,
                and a specific code-level remediation suggestion.
                Focus on real issues present in the actual code changes.
                Only report issues for files explicitly listed in the changed files.
                Do NOT report issues for files that don't appear in the code changes.
                """;
    }

    private String buildUserPrompt(ReviewInput input) {
        CodeContext context = input.context();
        StringBuilder sb = new StringBuilder();
        sb.append("Review the following merge request for code style issues.\n");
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

        appendDiffBlocks(sb, context);
        sb.append(promptContext.surroundingCode(context));
        sb.append(promptContext.relatedFiles(context));
        appendDependencyContext(sb, context);
        appendStaticFindings(sb, input);

        return sb.toString();
    }

    private void appendDiffBlocks(StringBuilder sb, CodeContext context) {
        if (context.diffBlocks() == null || context.diffBlocks().isEmpty()) {
            return;
        }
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

    private void appendDependencyContext(StringBuilder sb, CodeContext context) {
        if (context.dependencyGraph() != null) {
            sb.append("## Dependency Context\n");
            sb.append(context.dependencyGraph()).append("\n\n");
        }
    }

    private void appendStaticFindings(StringBuilder sb, ReviewInput input) {
        List<ToolFinding> findings = staticFindingSelector.select(input, "checkstyle");
        if (findings.isEmpty()) {
            return;
        }
        sb.append("## Static Analysis Findings (Checkstyle, changed files only)\n");
        for (ToolFinding finding : findings) {
            sb.append("- [").append(finding.ruleId()).append("] ")
                    .append(finding.filePath()).append(":").append(finding.lineStart())
                    .append(" ").append(bounded(finding.message())).append("\n");
        }
        sb.append("\n");
    }

    private static String bounded(String message) {
        if (message == null) {
            return "";
        }
        return message.length() <= MAX_MESSAGE_LENGTH
                ? message
                : message.substring(0, MAX_MESSAGE_LENGTH) + "...";
    }
}
