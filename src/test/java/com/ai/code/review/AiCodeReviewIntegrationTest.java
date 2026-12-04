package com.ai.code.review;

import com.ai.code.review.aggregation.ResultAggregator;
import com.ai.code.review.application.ReviewTaskEventListener;
import com.ai.code.review.context.ContextBuilder;
import com.ai.code.review.contract.AggregatedReport;
import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.CodeContext;
import com.ai.code.review.contract.CommentPublicationStore;
import com.ai.code.review.contract.CommentPublisher;
import com.ai.code.review.contract.MergeRequestMetadata;
import com.ai.code.review.contract.OrchestrationResult;
import com.ai.code.review.contract.ReviewAgent;
import com.ai.code.review.contract.ReviewEventStore;
import com.ai.code.review.contract.ReviewInput;
import com.ai.code.review.contract.ReviewResult;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ReviewTaskEvent;
import com.ai.code.review.contract.ScmClient;
import com.ai.code.review.contract.StaticAnalysisReport;
import com.ai.code.review.contract.ToolExecutionStatus;
import com.ai.code.review.contract.TriggerEvent;
import com.ai.code.review.memory.MemoryService;
import com.ai.code.review.orchestration.OrchestratorAgent;
import com.ai.code.review.report.ReportGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.util.AopTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Integration test for the AI Code Review Assistant.
 *
 * Verifies the full pipeline end-to-end with mocked external dependencies.
 * Tests the GitLab-driven ContextBuilder diff parsing, OrchestratorAgent
 * multi-agent dispatch, ResultAggregator dedup/sorting, ReportGenerator
 * markdown generation, and CommentPublisher publication.
 *
 * Database and external API dependencies are mocked to allow standalone
 * execution without PostgreSQL or network access.
 */
@SpringBootTest(properties = {
    "spring.autoconfigure.exclude="
        + "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
        + "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration,"
        + "org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration,"
        + "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration",
    "spring.ai.openai.base-url=http://localhost:8080",
    "spring.ai.openai.api-key=test-key"
})
class AiCodeReviewIntegrationTest {

    @Autowired
    private ContextBuilder contextBuilder;

    @Autowired
    private OrchestratorAgent orchestrator;

    @Autowired
    private List<ReviewAgent> agents;

    @Autowired
    private ResultAggregator resultAggregator;

    @Autowired
    private ReportGenerator reportGenerator;

    @Autowired
    private ReviewTaskEventListener listener;

    @MockBean
    private ScmClient scmClient;

    @MockBean
    private ChatClient chatClient;

    @MockBean
    private MemoryService memoryService;

    @MockBean
    private CommentPublisher commentPublisher;

    @MockBean
    private ReviewEventStore reviewEventStore;

    @MockBean
    private CommentPublicationStore commentPublicationStore;

    private ChatClient.ChatClientRequestSpec requestSpec;
    private ChatClient.CallResponseSpec callSpec;
    private ChatClient.PromptSystemSpec systemSpec;
    private ChatClient.PromptUserSpec userSpec;

    private static final String SAMPLE_DIFF = """
            diff --git a/src/main/java/com/example/App.java b/src/main/java/com/example/App.java
            new file mode 100644
            index 0000000..abc1234
            --- /dev/null
            +++ b/src/main/java/com/example/App.java
            @@ -0,0 +1,20 @@
            +package com.example;
            +
            +import java.sql.Connection;
            +import java.sql.PreparedStatement;
            +import java.sql.ResultSet;
            +
            +public class App {
            +    public String findUser(String id) {
            +        String query = "SELECT * FROM users WHERE id = '" + id + "'";
            +        try {
            +            Connection conn = getConnection();
            +            PreparedStatement stmt = conn.prepareStatement(query);
            +            ResultSet rs = stmt.executeQuery();
            +        } catch (Exception e) {
            +        }
            +        return null;
            +    }
            +}
            """;

    private static final String AGENT_JSON_RESPONSE = """
            {
                "results": [{
                    "severity": "MAJOR",
                    "category": "sql-injection",
                    "filePath": "src/main/java/com/example/App.java",
                    "newLineStart": 8,
                    "newLineEnd": 8,
                    "title": "SQL Injection Risk",
                    "description": "User input is directly concatenated into SQL query string, creating a SQL injection vulnerability.",
                    "suggestion": "Use parameterized queries with PreparedStatement and avoid string concatenation."
                }]
            }
            """;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        // Setup ChatClient mock chain for all agents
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
        when(callSpec.content()).thenReturn(AGENT_JSON_RESPONSE);

        // Setup MemoryService mock — no rules are downgraded by default
        when(memoryService.isRuleDowngraded(anyString(), anyString())).thenReturn(false);

        // Review pipeline: the claim succeeds and the MR head stays at the task SHA.
        when(reviewEventStore.claim(anyString(), anyInt(), anyString(), any())).thenReturn(true);
        when(scmClient.getMergeRequest("123", 42)).thenReturn(mergeRequestMetadata());
    }

    // -----------------------------------------------------------------------
    // Full Pipeline Integration Test
    // -----------------------------------------------------------------------

    /**
     * Tests the full review pipeline from context building through
     * orchestration, aggregation, and report generation.
     */
    @Test
    void testFullPipelineFromContextToReport() {
        when(scmClient.getMergeRequestFiles("123", 42, "abc123def456", "main-sha"))
                .thenReturn(List.of(appChangedFile()));

        ReviewTask task = gitlabTask();

        // Act 1: Build CodeContext (ContextBuilder + GitDiffParser)
        CodeContext context = contextBuilder.build(task);

        assertNotNull(context, "CodeContext should not be null");
        assertEquals("group/project#42", context.prId());
        assertFalse(context.changedFiles().isEmpty(),
                "Changed files should be parsed from the SCM client");
        assertFalse(context.diffBlocks().isEmpty(),
                "Diff blocks should be parsed from diff content");

        ChangedFile changedFile = context.changedFiles().getFirst();
        assertEquals("src/main/java/com/example/App.java", changedFile.filePath());
        assertEquals(ChangeType.ADDED, changedFile.changeType());
        assertTrue(changedFile.additions() > 0, "Should have additions");

        // Task 5 populates a structured (possibly empty) dependency graph.
        assertNotNull(context.dependencyGraph(),
                "Dependency graph should be populated by Task 5");

        // Act 2: Orchestrate agents (OrchestratorAgent + all ReviewAgents)
        List<ReviewResult> results = orchestrator.orchestrate(input(context), agents).results();

        assertNotNull(results, "Results should not be null");
        assertFalse(results.isEmpty(),
                "Orchestration should produce at least one result");
        assertTrue(agents.size() >= 4,
                "Should have at least 4 agents: security, logic, architecture, code-style");

        // Verify agents were called (ChatClient was invoked)
        verify(chatClient, atLeast(agents.size())).prompt();

        // Act 3: Aggregate results (ResultAggregator)
        AggregatedReport aggregatedReport = resultAggregator.aggregate(results, task.prId());

        assertNotNull(aggregatedReport, "Aggregated report should not be null");
        assertEquals("group/project#42", aggregatedReport.prId());
        assertFalse(aggregatedReport.results().isEmpty(),
                "Aggregated report should contain results");

        int totalCount = aggregatedReport.criticalCount()
                + aggregatedReport.majorCount()
                + aggregatedReport.minorCount();
        assertTrue(totalCount > 0,
                "Report should have at least one finding with severity");

        // Act 4: Generate Markdown report (ReportGenerator)
        String markdown = reportGenerator.generateMarkdown(aggregatedReport);

        assertNotNull(markdown, "Markdown report should not be null");
        assertTrue(markdown.contains("AI Code Review Report"),
                "Report should have title header");
        assertTrue(markdown.contains("### Summary"),
                "Report should have Summary section");
        assertTrue(markdown.contains("### Findings by File"),
                "Report should have Findings by File section");
        assertTrue(markdown.contains("### Agent Summary"),
                "Report should have Agent Summary section");
        assertTrue(markdown.contains("src/main/java/com/example/App.java"),
                "Report should contain the reviewed file path");
    }

    /**
     * Exercises the listener end-to-end and asserts a finding reaches the
     * markdown passed to the {@link CommentPublisher}.
     */
    @Test
    void testFindingReachesPublishedMarkdown() {
        when(scmClient.getMergeRequestFiles("123", 42, "abc123def456", "main-sha"))
                .thenReturn(List.of(appChangedFile()));

        ReviewTaskEventListener target = AopTestUtils.getTargetObject(listener);
        target.onReviewTaskEvent(new ReviewTaskEvent(gitlabTask()));

        ArgumentCaptor<AggregatedReport> reportCaptor = ArgumentCaptor.forClass(AggregatedReport.class);
        ArgumentCaptor<String> markdownCaptor = ArgumentCaptor.forClass(String.class);
        verify(commentPublisher, times(1)).publish(
                eq(gitlabTask()), reportCaptor.capture(), markdownCaptor.capture());

        assertFalse(reportCaptor.getValue().results().isEmpty(),
                "Published report should contain at least one finding");
        assertTrue(markdownCaptor.getValue().contains("src/main/java/com/example/App.java"),
                "Published markdown should contain the reviewed file path");
    }

    /**
     * Tests that the pipeline handles an empty changed-file list gracefully.
     */
    @Test
    void testPipelineWithEmptyDiff() {
        when(scmClient.getMergeRequestFiles("123", 99, "sha", "main-sha"))
                .thenReturn(List.of());

        ReviewTask task = new ReviewTask(
                "gitlab", "123", "group/project", 99,
                "Empty MR", "", "feature", "main",
                "sha", "main-sha", TriggerEvent.GITLAB_MR_OPEN);

        // Build context with no changed files
        CodeContext context = contextBuilder.build(task);
        assertNotNull(context);
        assertTrue(context.changedFiles().isEmpty(),
                "No changed files for empty diff");

        // Orchestrate with empty context
        List<ReviewResult> results = orchestrator.orchestrate(input(context), agents).results();
        assertNotNull(results);

        // Aggregate
        AggregatedReport report = resultAggregator.aggregate(results, task.prId());
        assertNotNull(report);

        // Generate report
        String markdown = reportGenerator.generateMarkdown(report);
        assertNotNull(markdown);
        assertTrue(markdown.contains("AI Code Review Report"));
    }

    /**
     * Tests that the pipeline handles null context gracefully.
     */
    @Test
    void testPipelineWithNullContext() {
        OrchestrationResult orchestration = orchestrator.orchestrate(null, agents);
        assertNotNull(orchestration);
        assertTrue(orchestration.results().isEmpty(),
                "Null context should produce empty results");
    }

    // -----------------------------------------------------------------------
    // Agent Configuration Tests
    // -----------------------------------------------------------------------

    /**
     * Tests that all expected agent types are registered in the context.
     */
    @Test
    void testAllAgentTypesAreRegistered() {
        List<String> agentTypes = agents.stream()
                .map(ReviewAgent::getAgentType)
                .toList();

        assertTrue(agentTypes.contains("security"),
                "SecurityAgent should be registered");
        assertTrue(agentTypes.contains("logic"),
                "LogicAgent should be registered");
        assertTrue(agentTypes.contains("architecture"),
                "ArchitectureAgent should be registered");
        assertTrue(agentTypes.contains("code-style"),
                "CodeStyleAgent should be registered");
    }

    // -----------------------------------------------------------------------
    // Helper Methods
    // -----------------------------------------------------------------------

    private ReviewTask gitlabTask() {
        return new ReviewTask(
                "gitlab", "123", "group/project", 42,
                "Test MR", "Test description", "feature-branch", "main",
                "abc123def456", "main-sha", TriggerEvent.GITLAB_MR_OPEN);
    }

    private MergeRequestMetadata mergeRequestMetadata() {
        return new MergeRequestMetadata(
                "gitlab", "123", "group/project", 42,
                "Test MR", "Test description", "feature-branch", "main",
                "abc123def456", "main-sha");
    }

    private ChangedFile appChangedFile() {
        return new ChangedFile(
                "src/main/java/com/example/App.java",
                "src/main/java/com/example/App.java",
                ChangeType.ADDED,
                20,
                0,
                SAMPLE_DIFF,
                null,
                "// sample source\n".repeat(20),
                false);
    }

    private static ReviewInput input(CodeContext context) {
        return new ReviewInput(context, new StaticAnalysisReport(
                ToolExecutionStatus.UNSUPPORTED, List.of(),
                List.of("static analysis not run in this test"), Duration.ZERO));
    }
}
