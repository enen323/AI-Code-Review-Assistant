package com.ai.code.review.agent.logic;

import com.ai.code.review.agent.PromptContext;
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
 * Tests for LogicAgent verifying prompt construction, LLM interaction, and
 * centralized validation.
 */
class LogicAgentTest {

    private static final String FILE_PATH = "src/main/java/com/example/OrderService.java";
    private static final PromptContext PROMPT_CONTEXT = new PromptContext(PromptContext.DEFAULT_MAX_CONTEXT_CHARS);

    private ChatClient chatClient;
    private ChatClient.ChatClientRequestSpec requestSpec;
    private ChatClient.CallResponseSpec callSpec;
    private ChatClient.PromptSystemSpec systemSpec;
    private ChatClient.PromptUserSpec userSpec;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        chatClient = mock(ChatClient.class);
        requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        callSpec = mock(ChatClient.CallResponseSpec.class);
        systemSpec = mock(ChatClient.PromptSystemSpec.class);
        userSpec = mock(ChatClient.PromptUserSpec.class);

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
    void testAgentTypeIsLogic() {
        LogicAgent agent = new LogicAgent(chatClient, PROMPT_CONTEXT);
        assertEquals("logic", agent.getAgentType());
    }

    @Test
    void testReviewReturnsParsedResult() {
        when(callSpec.content()).thenReturn("""
                {
                    "results": [{
                        "severity": "MAJOR",
                        "category": "null-pointer",
                        "filePath": "src/main/java/com/example/OrderService.java",
                        "newLineStart": 25,
                        "newLineEnd": 25,
                        "title": "Null Pointer Risk",
                        "description": "getUser() may return null but result is dereferenced without null check.",
                        "suggestion": "Add null check before dereferencing user object."
                    }]
                }
                """);

        LogicAgent agent = new LogicAgent(chatClient, PROMPT_CONTEXT);
        List<ReviewResult> results = agent.review(input(createSampleContext("pr-1")));

        assertEquals(1, results.size());
        ReviewResult result = results.getFirst();
        assertEquals("logic", result.agentId());
        assertEquals(ReviewSeverity.MAJOR, result.severity());
        assertEquals("null-pointer", result.category());
        assertEquals(FILE_PATH, result.filePath());
        assertEquals(25, result.newLineStart());
        assertEquals(25, result.newLineEnd());
    }

    @Test
    void testSystemPromptContainsBugDetectionContext() {
        when(callSpec.content()).thenReturn(emptyReviewJson());

        new LogicAgent(chatClient, PROMPT_CONTEXT).review(input(createSampleContext("pr-2")));

        verify(systemSpec).text(argThat((String prompt) ->
                prompt.contains("bug")
                        && prompt.contains("Null Pointer")
                        && prompt.contains("Off-by-One")
                        && prompt.contains("Race Conditions")));
    }

    @Test
    void testUserPromptContainsCodeContext() {
        when(callSpec.content()).thenReturn(emptyReviewJson());

        new LogicAgent(chatClient, PROMPT_CONTEXT).review(input(createSampleContext("pr-3")));

        verify(userSpec).text(argThat((String prompt) ->
                prompt.contains("pr-3") && prompt.contains("Changed Files")));
    }

    @Test
    void testUserPromptContainsSurroundingCodeAndRelatedFiles() {
        when(callSpec.content()).thenReturn(emptyReviewJson());
        CodeContext sample = createSampleContext("pr-9");
        CodeContext context = new CodeContext(
                "pr-9", sample.changedFiles(), sample.diffBlocks(),
                List.of(new ContextWindow(FILE_PATH, 24, 25,
                        List.of("    void run(String id) {", "        return;"), false)),
                List.of(new RelatedFile("src/main/java/com/example/Order.java",
                        DependencyEdgeType.IMPORT, "class Order { }", false)),
                null, null, false, List.of());

        new LogicAgent(chatClient, PROMPT_CONTEXT).review(input(context));

        verify(userSpec).text(argThat((String prompt) ->
                prompt.contains("## Surrounding Code")
                        && prompt.contains("24:     void run(String id) {")
                        && prompt.contains("## Related files")
                        && prompt.contains("class Order { }")));
    }

    @Test
    void testHallucinatedPathIsDropped() {
        when(callSpec.content()).thenReturn("""
                {
                    "results": [{
                        "severity": "MAJOR",
                        "category": "null-pointer",
                        "filePath": "src/main/java/com/example/Missing.java",
                        "newLineStart": 1,
                        "newLineEnd": 1,
                        "title": "t",
                        "description": "d",
                        "suggestion": "s"
                    }]
                }
                """);

        List<ReviewResult> results = new LogicAgent(chatClient, PROMPT_CONTEXT).review(input(createSampleContext("pr-4")));

        assertTrue(results.isEmpty());
    }

    @Test
    void testLlmFailurePropagatesToOrchestrator() {
        when(callSpec.content()).thenThrow(new RuntimeException("LLM API error"));

        LogicAgent agent = new LogicAgent(chatClient, PROMPT_CONTEXT);
        ReviewInput input = input(createSampleContext("pr-5"));

        RuntimeException error = assertThrows(RuntimeException.class, () -> agent.review(input));
        assertTrue(error.getMessage().contains("LLM API error"));
    }

    @Test
    void testEmptyLlmResultsReturnNoFindings() {
        when(callSpec.content()).thenReturn(emptyReviewJson());

        List<ReviewResult> results = new LogicAgent(chatClient, PROMPT_CONTEXT).review(input(createSampleContext("pr-6")));

        assertTrue(results.isEmpty());
    }

    private static ReviewInput input(CodeContext context) {
        return new ReviewInput(context,
                new StaticAnalysisReport(ToolExecutionStatus.SUCCESS, List.of(), List.of(), Duration.ZERO));
    }

    private static CodeContext createSampleContext(String prId) {
        String content = lines(50);
        ChangedFile changedFile = new ChangedFile(
                FILE_PATH, FILE_PATH, ChangeType.MODIFIED,
                3, 1, "diff content here", content, content, false);
        DiffBlock diffBlock = new DiffBlock(
                FILE_PATH, 23, 25, 3, 5,
                "@@ -23,3 +25,5 @@",
                List.of(new DiffLine(LineType.CONTEXT, 0, 0, " public void processOrder(Order order) {"),
                        new DiffLine(LineType.CONTEXT, 0, 0, "+  user.sendNotification();")));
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
