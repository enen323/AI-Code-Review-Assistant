package com.ai.code.review.agent.security;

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
 * Security review agent that analyzes code changes for security vulnerabilities.
 *
 * Uses Spring AI ChatClient with a security-expert system prompt to identify
 * issues such as SQL injection, XSS, command injection, path traversal,
 * hardcoded secrets, insecure cryptography, authentication flaws, and
 * dependency vulnerabilities. SpotBugs findings on changed files are injected
 * as prompt context; the real static-analysis results are merged by the
 * application pipeline, not fabricated here.
 */
@Component
public class SecurityAgent implements ReviewAgent {

    private static final Logger log = LoggerFactory.getLogger(SecurityAgent.class);
    private static final int MAX_MESSAGE_LENGTH = 300;

    private final ChatClient chatClient;
    private final StaticFindingSelector staticFindingSelector;
    private final PromptContext promptContext;
    private final ReviewResultValidator validator = new ReviewResultValidator();

    public SecurityAgent(ChatClient chatClient, StaticFindingSelector staticFindingSelector,
                         PromptContext promptContext) {
        this.chatClient = chatClient;
        this.staticFindingSelector = staticFindingSelector;
        this.promptContext = promptContext;
    }

    @Override
    public String getAgentType() {
        return "security";
    }

    @Override
    public List<ReviewResult> review(ReviewInput input) {
        CodeContext context = input.context();
        log.debug("SecurityAgent reviewing PR: {}", context.prId());

        List<ReviewResult> results = new ArrayList<>();
        for (ReviewResult candidate : callLlmForReview(input)) {
            ValidationResult validation = validator.validate(candidate, context.changedFiles());
            if (validation.valid()) {
                results.add(validation.normalized());
            } else {
                log.warn("SecurityAgent dropped finding for PR {}: {}",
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
        CodeContext context = input.context();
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
                You are a world-class cybersecurity expert specializing in secure code review.
                Your role is to analyze code changes for security vulnerabilities with precision.

                Focus on these vulnerability categories:
                - SQL Injection: Unsanitized user input concatenated into SQL queries
                - Cross-Site Scripting (XSS): Unsafe rendering of user-controlled data in HTML/JS
                - Command Injection: Unsanitized input used in OS command execution
                - Path Traversal: Unsafe file path operations with user input
                - Hardcoded Secrets: API keys, passwords, tokens, or certificates in source code
                - Insecure Cryptography: Weak algorithms (MD5, SHA-1, DES), improper key management
                - Authentication/Authorization Flaws: Missing permission checks, weak session handling
                - Dependency Vulnerabilities: Known vulnerable library versions in build files
                - Security Misconfiguration: Permissive CORS, missing security headers, debug endpoints
                - Insecure Deserialization: Unsafe deserialization of untrusted data

                For ALL security vulnerabilities you identify, return a list of structured results.
                Each result must include the affected file path (from the diff), a positionType
                (NEW, OLD, or FILE), the matching line numbers, a clear title, detailed description
                including potential impact, and a specific code-level remediation suggestion.
                Focus on real issues present in the actual code changes. Only report issues for
                files explicitly listed in the changed files.
                Do NOT report issues for files that don't appear in the code changes.
                """;
    }

    private String buildUserPrompt(ReviewInput input) {
        CodeContext context = input.context();
        StringBuilder sb = new StringBuilder();
        sb.append("Review the following merge request for security vulnerabilities.\n");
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
        List<ToolFinding> findings = staticFindingSelector.select(input, "spotbugs");
        if (findings.isEmpty()) {
            return;
        }
        sb.append("## Static Analysis Findings (SpotBugs, changed files only)\n");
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
