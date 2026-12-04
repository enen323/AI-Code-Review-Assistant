package com.ai.code.review.agent.codestyle;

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
 * Tests for CodeStyleAgent verifying prompt construction, LLM interaction,
 * Checkstyle finding injection, and centralized validation.
 */
class CodeStyleAgentTest {

    private static final String FILE_PATH = "src/main/java/com/example/MyClass.java";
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
    void testAgentTypeIsCodeStyle() {
        CodeStyleAgent agent = new CodeStyleAgent(chatClient, selector, PROMPT_CONTEXT);
        assertEquals("code-style", agent.getAgentType());
    }

    @Test
    void testReviewReturnsParsedResult() {
        when(callSpec.content()).thenReturn("""
                {
                    "results": [{
                        "severity": "MAJOR",
                        "category": "naming-convention",
                        "filePath": "src/main/java/com/example/MyClass.java",
                        "newLineStart": 15,
                        "newLineEnd": 15,
                        "title": "Invalid Naming Convention",
                        "description": "Variable 'my_variable' uses snake_case instead of camelCase.",
                        "suggestion": "Rename 'my_variable' to 'myVariable'."
                    }]
                }
                """);

        CodeStyleAgent agent = new CodeStyleAgent(chatClient, selector, PROMPT_CONTEXT);
        List<ReviewResult> results = agent.review(input(createSampleContext("pr-1"), emptyReport()));

        assertEquals(1, results.size());
        ReviewResult result = results.getFirst();
        assertEquals("code-style", result.agentId());
        assertEquals(ReviewSeverity.MAJOR, result.severity());
        assertEquals(FILE_PATH, result.filePath());
        assertEquals(15, result.newLineStart());
        assertEquals(15, result.newLineEnd());
    }

    @Test
    void testSystemPromptContainsCodeStyleContext() {
        when(callSpec.content()).thenReturn(emptyReviewJson());

        new CodeStyleAgent(chatClient, selector, PROMPT_CONTEXT).review(input(createSampleContext("pr-2"), emptyReport()));

        verify(systemSpec).text(argThat((String prompt) ->
                prompt.contains("Naming Conventions")
                        && prompt.contains("camelCase")
                        && prompt.contains("Dead Code")
                        && prompt.contains("Java Best Practices")));
    }

    @Test
    void testUserPromptContainsCodeContext() {
        when(callSpec.content()).thenReturn(emptyReviewJson());

        new CodeStyleAgent(chatClient, selector, PROMPT_CONTEXT).review(input(createSampleContext("pr-3"), emptyReport()));

        verify(userSpec).text(argThat((String prompt) ->
                prompt.contains("pr-3") && prompt.contains("Changed Files")));
    }

    @Test
    void testUserPromptContainsSurroundingCodeAndRelatedFiles() {
        when(callSpec.content()).thenReturn(emptyReviewJson());
        CodeContext sample = createSampleContext("pr-9");
        CodeContext context = new CodeContext(
                "pr-9", sample.changedFiles(), sample.diffBlocks(),
                List.of(new ContextWindow(FILE_PATH, 11, 12,
                        List.of("    public void process() {", "        int x = 1;"), false)),
                List.of(new RelatedFile("src/main/java/com/example/Helper.java",
                        DependencyEdgeType.IMPORT, "class Helper { }", false)),
                null, null, false, List.of());

        new CodeStyleAgent(chatClient, selector, PROMPT_CONTEXT).review(input(context, emptyReport()));

        verify(userSpec).text(argThat((String prompt) ->
                prompt.contains("## Surrounding Code")
                        && prompt.contains("11:     public void process() {")
                        && prompt.contains("## Related files")
                        && prompt.contains("class Helper { }")));
    }

    @Test
    void testCheckstyleFindingsOnChangedFilesAreInjectedIntoPrompt() {
        when(callSpec.content()).thenReturn(emptyReviewJson());
        StaticAnalysisReport report = new StaticAnalysisReport(
                ToolExecutionStatus.SUCCESS,
                List.of(
                        new ToolFinding("checkstyle", "MagicNumber", ReviewSeverity.MINOR,
                                "STYLE", FILE_PATH, 10, 10, "Magic number 100 detected"),
                        new ToolFinding("checkstyle", "UnchangedRule", ReviewSeverity.INFO,
                                "STYLE", "src/main/java/com/example/Unchanged.java", 1, 1,
                                "Finding on unchanged file")),
                List.of(),
                Duration.ofMillis(1));

        new CodeStyleAgent(chatClient, selector, PROMPT_CONTEXT).review(input(createSampleContext("pr-4"), report));

        verify(userSpec).text(argThat((String prompt) ->
                prompt.contains("Static Analysis Findings (Checkstyle")
                        && prompt.contains("MagicNumber")
                        && !prompt.contains("UnchangedRule")));
    }

    @Test
    void testHallucinatedPathIsDropped() {
        when(callSpec.content()).thenReturn("""
                {
                    "results": [{
                        "severity": "MAJOR",
                        "category": "naming",
                        "filePath": "src/main/java/com/example/Missing.java",
                        "newLineStart": 1,
                        "newLineEnd": 1,
                        "title": "t",
                        "description": "d",
                        "suggestion": "s"
                    }]
                }
                """);

        List<ReviewResult> results = new CodeStyleAgent(chatClient, selector, PROMPT_CONTEXT)
                .review(input(createSampleContext("pr-5"), emptyReport()));

        assertTrue(results.isEmpty());
    }

    @Test
    void testLlmFailurePropagatesToOrchestrator() {
        when(callSpec.content()).thenThrow(new RuntimeException("LLM API error"));

        CodeStyleAgent agent = new CodeStyleAgent(chatClient, selector, PROMPT_CONTEXT);
        ReviewInput input = input(createSampleContext("pr-6"), emptyReport());

        RuntimeException error = assertThrows(RuntimeException.class, () -> agent.review(input));
        assertTrue(error.getMessage().contains("LLM API error"));
    }

    @Test
    void testEmptyLlmResultsReturnNoFindings() {
        when(callSpec.content()).thenReturn(emptyReviewJson());

        List<ReviewResult> results = new CodeStyleAgent(chatClient, selector, PROMPT_CONTEXT)
                .review(input(createSampleContext("pr-7"), emptyReport()));

        assertTrue(results.isEmpty());
    }

    private static ReviewInput input(CodeContext context, StaticAnalysisReport report) {
        return new ReviewInput(context, report);
    }

    private static StaticAnalysisReport emptyReport() {
        return new StaticAnalysisReport(ToolExecutionStatus.SUCCESS, List.of(), List.of(), Duration.ZERO);
    }

    private static CodeContext createSampleContext(String prId) {
        String content = lines(50);
        ChangedFile changedFile = new ChangedFile(
                FILE_PATH, FILE_PATH, ChangeType.MODIFIED,
                5, 2, "public void process() { int x = 100; }", content, content, false);
        DiffBlock diffBlock = new DiffBlock(
                FILE_PATH, 10, 12, 5, 8,
                "@@ -10,5 +12,8 @@",
                List.of(new DiffLine(LineType.CONTEXT, 0, 0, " public void process() {"),
                        new DiffLine(LineType.CONTEXT, 0, 0, "+    int x = calculateValue();")));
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
