package com.ai.code.review.agent.architecture;

import com.ai.code.review.agent.PromptContext;
import com.ai.code.review.contract.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;

/**
 * Tests for ArchitectureAgent verifying prompt construction, LLM interaction,
 * dependency-graph injection, and centralized validation.
 */
class ArchitectureAgentTest {

    private static final String FILE_PATH = "src/main/java/com/example/controller/UserController.java";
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
    void testAgentTypeIsArchitecture() {
        ArchitectureAgent agent = new ArchitectureAgent(chatClient, PROMPT_CONTEXT);
        assertEquals("architecture", agent.getAgentType());
    }

    @Test
    void testReviewReturnsParsedResult() {
        when(callSpec.content()).thenReturn("""
                {
                    "results": [{
                        "severity": "CRITICAL",
                        "category": "layer-violation",
                        "filePath": "src/main/java/com/example/controller/UserController.java",
                        "newLineStart": 25,
                        "newLineEnd": 25,
                        "title": "Layer Violation",
                        "description": "Controller directly calls repository layer.",
                        "suggestion": "Introduce a Service layer between Controller and Repository."
                    }]
                }
                """);

        ArchitectureAgent agent = new ArchitectureAgent(chatClient, PROMPT_CONTEXT);
        List<ReviewResult> results = agent.review(input(createSampleContext("pr-1"), emptyReport()));

        assertEquals(1, results.size());
        ReviewResult result = results.getFirst();
        assertEquals("architecture", result.agentId());
        assertEquals(ReviewSeverity.CRITICAL, result.severity());
        assertEquals(FILE_PATH, result.filePath());
        assertEquals(25, result.newLineStart());
    }

    @Test
    void testSystemPromptContainsArchitectureContext() {
        when(callSpec.content()).thenReturn(emptyReviewJson());

        new ArchitectureAgent(chatClient, PROMPT_CONTEXT).review(input(createSampleContext("pr-2"), emptyReport()));

        verify(systemSpec).text(argThat((String prompt) ->
                prompt.contains("Layering Violations")
                        && prompt.contains("Circular Dependencies")
                        && prompt.contains("Single Responsibility Principle")
                        && prompt.contains("API Design")));
    }

    @Test
    void testUserPromptContainsDependencyGraphAndStaticSummary() {
        when(callSpec.content()).thenReturn(emptyReviewJson());
        StaticAnalysisReport report = new StaticAnalysisReport(
                ToolExecutionStatus.PARTIAL,
                List.of(new ToolFinding("spotbugs", "RULE", ReviewSeverity.MAJOR,
                        "SECURITY", FILE_PATH, 1, 1, "message")),
                List.of("checkstyle timed out"),
                Duration.ofMillis(5));

        new ArchitectureAgent(chatClient, PROMPT_CONTEXT).review(input(createSampleContext("pr-3"), report));

        verify(userSpec).text(argThat((String prompt) ->
                prompt.contains("pr-3")
                        && prompt.contains("Changed Files")
                        && prompt.contains("Dependency Graph")
                        && prompt.contains("Static Analysis Summary")
                        && prompt.contains("PARTIAL")
                        && prompt.contains("checkstyle timed out")));
    }

    @Test
    void testHallucinatedPathIsDropped() {
        when(callSpec.content()).thenReturn("""
                {
                    "results": [{
                        "severity": "MAJOR",
                        "category": "layer-violation",
                        "filePath": "src/main/java/com/example/Missing.java",
                        "newLineStart": 1,
                        "newLineEnd": 1,
                        "title": "t",
                        "description": "d",
                        "suggestion": "s"
                    }]
                }
                """);

        List<ReviewResult> results = new ArchitectureAgent(chatClient, PROMPT_CONTEXT)
                .review(input(createSampleContext("pr-4"), emptyReport()));

        assertTrue(results.isEmpty());
    }

    @Test
    void testLlmFailurePropagatesToOrchestrator() {
        when(callSpec.content()).thenThrow(new RuntimeException("LLM API error"));

        ArchitectureAgent agent = new ArchitectureAgent(chatClient, PROMPT_CONTEXT);
        ReviewInput input = input(createSampleContext("pr-5"), emptyReport());

        RuntimeException error = assertThrows(RuntimeException.class, () -> agent.review(input));
        assertTrue(error.getMessage().contains("LLM API error"));
    }

    @Test
    void testEmptyLlmResultsReturnNoFindings() {
        when(callSpec.content()).thenReturn(emptyReviewJson());

        List<ReviewResult> results = new ArchitectureAgent(chatClient, PROMPT_CONTEXT)
                .review(input(createSampleContext("pr-6"), emptyReport()));

        assertTrue(results.isEmpty());
    }

    @Test
    void testUserPromptContainsBoundedRelatedFileContent() {
        when(callSpec.content()).thenReturn(emptyReviewJson());
        List<RelatedFile> relatedFiles = IntStream.range(0, 20)
                .mapToObj(i -> new RelatedFile("src/main/java/Related" + i + ".java",
                        DependencyEdgeType.IMPORT, "class Related" + i + " { }", false))
                .toList();
        CodeContext context = new CodeContext(
                "pr-7", createSampleContext("pr-7").changedFiles(),
                createSampleContext("pr-7").diffBlocks(), List.of(), relatedFiles,
                null, null, false, List.of());

        new ArchitectureAgent(chatClient, new PromptContext(400))
                .review(input(context, emptyReport()));

        verify(userSpec).text(argThat((String prompt) -> {
            int start = prompt.indexOf("## Related files");
            int next = prompt.indexOf("\n## ", start + 1);
            String section = next < 0 ? prompt.substring(start) : prompt.substring(start, next);
            return prompt.contains("### src/main/java/Related0.java (IMPORT)")
                    && prompt.contains("class Related0 { }")
                    && section.contains("truncated")
                    && section.length() <= 400;
        }));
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
                3, 1, "@RestController public class UserController { }", content, content, false);
        DiffBlock diffBlock = new DiffBlock(
                FILE_PATH, 23, 25, 3, 5,
                "@@ -23,3 +25,5 @@",
                List.of(new DiffLine(LineType.CONTEXT, 0, 0, " @RestController"),
                        new DiffLine(LineType.CONTEXT, 0, 0, "+    private UserRepository userRepository;")));
        return new CodeContext(
                prId,
                List.of(changedFile),
                List.of(diffBlock),
                null,
                null,
                new DependencyGraph(Set.of(FILE_PATH), Set.of()),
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
