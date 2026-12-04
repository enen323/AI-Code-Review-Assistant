package com.ai.code.review.agent.security;

import com.ai.code.review.agent.PromptContext;
import com.ai.code.review.agent.StaticFindingSelector;
import com.ai.code.review.contract.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

/**
 * Tests for SecurityAgent verifying prompt construction, LLM interaction, static
 * finding injection, and centralized validation.
 */
class SecurityAgentTest {

    private static final String FILE_PATH = "src/main/java/com/example/UserRepository.java";
    private static final PromptContext PROMPT_CONTEXT = new PromptContext(PromptContext.DEFAULT_MAX_CONTEXT_CHARS);

    private ChatClient chatClient;
    private ChatClient.ChatClientRequestSpec requestSpec;
    private ChatClient.CallResponseSpec callSpec;
    private ChatClient.PromptSystemSpec systemSpec;
    private ChatClient.PromptUserSpec userSpec;
    private StaticFindingSelector selector;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        chatClient = mock(ChatClient.class);
        requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        callSpec = mock(ChatClient.CallResponseSpec.class);
        systemSpec = mock(ChatClient.PromptSystemSpec.class);
        userSpec = mock(ChatClient.PromptUserSpec.class);
        selector = new StaticFindingSelector(50);

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(any(Consumer.class))).thenAnswer(invocation -> {
            Consumer<ChatClient.PromptSystemSpec> consumer = invocation.getArgument(0);
            consumer.accept(systemSpec);
            return requestSpec;
        });
        when(requestSpec.user(any(Consumer.class))).thenAnswer(invocation -> {
            Consumer<ChatClient.PromptUserSpec> consumer = invocation.getArgument(0);
            consumer.accept(userSpec);
            return requestSpec;
        });
        when(requestSpec.call()).thenReturn(callSpec);
        when(systemSpec.text(anyString())).thenReturn(systemSpec);
        when(userSpec.text(anyString())).thenReturn(userSpec);
    }

    @Test
    void testAgentTypeIsSecurity() {
        SecurityAgent agent = new SecurityAgent(chatClient, selector, PROMPT_CONTEXT);
        assertEquals("security", agent.getAgentType());
    }

    @Test
    void testReviewReturnsParsedResult() {
        when(callSpec.content()).thenReturn("""
                {
                    "results": [{
                        "severity": "CRITICAL",
                        "category": "sql-injection",
                        "filePath": "src/main/java/com/example/UserRepository.java",
                        "newLineStart": 42,
                        "newLineEnd": 45,
                        "title": "SQL Injection Vulnerability",
                        "description": "User input is directly concatenated into SQL query string.",
                        "suggestion": "Use parameterized queries with PreparedStatement."
                    }]
                }
                """);

        SecurityAgent agent = new SecurityAgent(chatClient, selector, PROMPT_CONTEXT);
        List<ReviewResult> results = agent.review(input(createSampleContext("pr-1"), emptyReport()));

        assertEquals(1, results.size());
        ReviewResult result = results.getFirst();
        assertEquals("security", result.agentId());
        assertEquals(ReviewSeverity.CRITICAL, result.severity());
        assertEquals("sql-injection", result.category());
        assertEquals(FILE_PATH, result.filePath());
        assertEquals(42, result.newLineStart());
        assertEquals(45, result.newLineEnd());
        assertEquals(PositionType.NEW, result.positionType());
    }

    @Test
    void testSystemPromptContainsSecurityContext() {
        when(callSpec.content()).thenReturn(emptyReviewJson());

        new SecurityAgent(chatClient, selector, PROMPT_CONTEXT).review(input(createSampleContext("pr-2"), emptyReport()));

        verify(systemSpec).text(argThat((String prompt) ->
                prompt.contains("security")
                        && prompt.contains("SQL Injection")
                        && prompt.contains("XSS")
                        && prompt.contains("Authentication/Authorization")));
    }

    @Test
    void testUserPromptContainsCodeContext() {
        when(callSpec.content()).thenReturn(emptyReviewJson());

        new SecurityAgent(chatClient, selector, PROMPT_CONTEXT).review(input(createSampleContext("pr-3"), emptyReport()));

        verify(userSpec).text(argThat((String prompt) ->
                prompt.contains("pr-3") && prompt.contains("Changed Files")));
    }

    @Test
    void testUserPromptContainsSurroundingCodeWithLineNumbers() {
        when(callSpec.content()).thenReturn(emptyReviewJson());
        CodeContext sample = createSampleContext("pr-9");
        CodeContext context = new CodeContext(
                "pr-9", sample.changedFiles(), sample.diffBlocks(),
                List.of(new ContextWindow(FILE_PATH, 40, 42,
                        List.of("    public User findUser(String id) {", "        return null;", "    }"), false)),
                List.of(), null, null, false, List.of());

        new SecurityAgent(chatClient, selector, PROMPT_CONTEXT).review(input(context, emptyReport()));

        verify(userSpec).text(argThat((String prompt) ->
                prompt.contains("## Surrounding Code")
                        && prompt.contains("### " + FILE_PATH + ":40-42")
                        && prompt.contains("40:     public User findUser(String id) {")
                        && prompt.contains("42:     }")));
    }

    @Test
    void testSpotBugsFindingsOnChangedFilesAreInjectedIntoPrompt() {
        when(callSpec.content()).thenReturn(emptyReviewJson());
        StaticAnalysisReport report = new StaticAnalysisReport(
                ToolExecutionStatus.SUCCESS,
                List.of(
                        new ToolFinding("spotbugs", "EMPTY_CATCH_BLOCK", ReviewSeverity.MAJOR,
                                "SECURITY", FILE_PATH, 25, 25, "Empty catch block detected"),
                        new ToolFinding("spotbugs", "IGNORED_ELSEWHERE", ReviewSeverity.MINOR,
                                "SECURITY", "src/main/java/com/example/Unchanged.java", 1, 1,
                                "Finding on unchanged file")),
                List.of(),
                Duration.ofMillis(1));

        new SecurityAgent(chatClient, selector, PROMPT_CONTEXT).review(input(createSampleContext("pr-4"), report));

        verify(userSpec).text(argThat((String prompt) ->
                prompt.contains("Static Analysis Findings (SpotBugs")
                        && prompt.contains("EMPTY_CATCH_BLOCK")
                        && !prompt.contains("IGNORED_ELSEWHERE")));
    }

    @Test
    void testHallucinatedPathIsDropped() {
        when(callSpec.content()).thenReturn("""
                {
                    "results": [{
                        "severity": "MAJOR",
                        "category": "xss",
                        "filePath": "src/main/java/com/example/Missing.java",
                        "newLineStart": 1,
                        "newLineEnd": 2,
                        "title": "XSS",
                        "description": "d",
                        "suggestion": "s"
                    }]
                }
                """);

        List<ReviewResult> results = new SecurityAgent(chatClient, selector, PROMPT_CONTEXT)
                .review(input(createSampleContext("pr-5"), emptyReport()));

        assertTrue(results.isEmpty(), "Hallucinated path must be rejected");
    }

    @Test
    void testLineOverflowIsDropped() {
        when(callSpec.content()).thenReturn("""
                {
                    "results": [{
                        "severity": "MAJOR",
                        "category": "xss",
                        "filePath": "src/main/java/com/example/UserRepository.java",
                        "newLineStart": 1,
                        "newLineEnd": 9999,
                        "title": "XSS",
                        "description": "d",
                        "suggestion": "s"
                    }]
                }
                """);

        List<ReviewResult> results = new SecurityAgent(chatClient, selector, PROMPT_CONTEXT)
                .review(input(createSampleContext("pr-6"), emptyReport()));

        assertTrue(results.isEmpty(), "Line overflow must be rejected");
    }

    @Test
    void testLlmFailurePropagatesToOrchestrator() {
        when(callSpec.content()).thenThrow(new RuntimeException("LLM API error"));

        SecurityAgent agent = new SecurityAgent(chatClient, selector, PROMPT_CONTEXT);
        ReviewInput input = input(createSampleContext("pr-7"), emptyReport());

        RuntimeException error = assertThrows(RuntimeException.class, () -> agent.review(input));
        assertTrue(error.getMessage().contains("LLM API error"));
    }

    @Test
    void testEmptyLlmResultsReturnNoFindings() {
        when(callSpec.content()).thenReturn(emptyReviewJson());

        List<ReviewResult> results = new SecurityAgent(chatClient, selector, PROMPT_CONTEXT)
                .review(input(createSampleContext("pr-8"), emptyReport()));

        assertTrue(results.isEmpty());
    }

    private static ReviewInput input(CodeContext context, StaticAnalysisReport report) {
        return new ReviewInput(context, report);
    }

    private static StaticAnalysisReport emptyReport() {
        return new StaticAnalysisReport(ToolExecutionStatus.SUCCESS, List.of(), List.of(), Duration.ZERO);
    }

    private static CodeContext createSampleContext(String prId) {
        String content = lines(60);
        ChangedFile changedFile = new ChangedFile(
                FILE_PATH, FILE_PATH, ChangeType.MODIFIED,
                5, 2, "diff content here", content, content, false);
        DiffBlock diffBlock = new DiffBlock(
                FILE_PATH, 40, 42, 5, 8,
                "@@ -40,5 +42,8 @@",
                List.of(new DiffLine(LineType.CONTEXT, 0, 0, " public User findUser(String id) {"),
                        new DiffLine(LineType.CONTEXT, 0, 0, "+    String query = \"SELECT * FROM users WHERE id = ?\";")));
        return new CodeContext(
                prId,
                List.of(changedFile),
                List.of(diffBlock),
                null,
                null,
                null,
                null,
                false,
                List.of());
    }

    private static String lines(int count) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(i -> "line " + i)
                .collect(Collectors.joining("\n"));
    }

    private static String emptyReviewJson() {
        return """
                {
                    "results": []
                }
                """;
    }
}
