package com.ai.code.review.application;

import com.ai.code.review.aggregation.ResultAggregator;
import com.ai.code.review.context.ContextBuilder;
import com.ai.code.review.context.ReviewLimits;
import com.ai.code.review.context.SourceWorkspaceService;
import com.ai.code.review.contract.AgentExecutionStatus;
import com.ai.code.review.contract.AggregatedReport;
import com.ai.code.review.contract.BuildSystem;
import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.CodeContext;
import com.ai.code.review.contract.CommentPublication;
import com.ai.code.review.contract.CommentPublisher;
import com.ai.code.review.contract.MergeRequestMetadata;
import com.ai.code.review.contract.OrchestrationResult;
import com.ai.code.review.contract.PositionType;
import com.ai.code.review.contract.ReviewEventStore;
import com.ai.code.review.contract.ReviewInput;
import com.ai.code.review.contract.ReviewResult;
import com.ai.code.review.contract.ReviewSeverity;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ReviewTaskEvent;
import com.ai.code.review.contract.ScmClient;
import com.ai.code.review.contract.SourceWorkspace;
import com.ai.code.review.contract.StaticAnalysisTool;
import com.ai.code.review.contract.ToolExecutionResult;
import com.ai.code.review.contract.ToolExecutionStatus;
import com.ai.code.review.contract.ToolFinding;
import com.ai.code.review.contract.TriggerEvent;
import com.ai.code.review.memory.FalsePositiveFilter;
import com.ai.code.review.orchestration.OrchestratorAgent;
import com.ai.code.review.report.ReportGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Pipeline tests for {@link ReviewApplicationService}: exact step order,
 * idempotency claim, stale-head discard, failure marking, finally cleanup,
 * and enhancement-step failure isolation.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ReviewApplicationServiceTest {

    private static final String REPOSITORY_ID = "123";
    private static final String REPOSITORY_PATH = "group/project";
    private static final int MERGE_REQUEST_ID = 42;
    private static final String SOURCE_SHA = "source-sha";
    private static final String TARGET_SHA = "target-sha";
    private static final String FILE_PATH = "src/main/java/com/example/App.java";

    private final List<String> calls = new ArrayList<>();

    @Mock
    private ScmClient scmClient;
    @Mock
    private ReviewEventStore reviewEventStore;
    @Mock
    private ContextBuilder contextBuilder;
    @Mock
    private StaticAnalysisTool staticAnalysisTool;
    @Mock
    private OrchestratorAgent orchestrator;
    @Mock
    private FalsePositiveFilter falsePositiveFilter;
    @Mock
    private ResultAggregator resultAggregator;
    @Mock
    private ReportGenerator reportGenerator;
    @Mock
    private CommentPublisher commentPublisher;

    private SourceWorkspaceService workspaceService;
    private ReviewApplicationService service;
    private ReviewTaskEvent event;
    private ReviewTask task;
    private CodeContext context;
    private AggregatedReport aggregatedReport;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        workspaceService = new SourceWorkspaceService(scmClient, ReviewLimits.defaults());
        service = new ReviewApplicationService(
                scmClient, reviewEventStore, contextBuilder, workspaceService,
                staticAnalysisTool, orchestrator, List.of(),
                falsePositiveFilter, resultAggregator, reportGenerator, commentPublisher);

        task = new ReviewTask("gitlab", REPOSITORY_ID, REPOSITORY_PATH, MERGE_REQUEST_ID,
                "Title", "Description", "feature", "main",
                SOURCE_SHA, null, TriggerEvent.GITLAB_MR_UPDATE);
        event = new ReviewTaskEvent(task);

        ChangedFile changedFile = new ChangedFile(FILE_PATH, FILE_PATH, ChangeType.MODIFIED,
                1, 0, "diff", "old content", "new content", false);
        SourceWorkspace workspace = new SourceWorkspace(
                tempDir, SOURCE_SHA, TARGET_SHA, BuildSystem.MAVEN, List.of(FILE_PATH));
        context = new CodeContext(REPOSITORY_PATH + "#" + MERGE_REQUEST_ID,
                List.of(changedFile), List.of(), List.of(), List.of(), null, workspace, true,
                List.of("context diagnostic"));
        aggregatedReport = new AggregatedReport(context.prId(), "Found 1 major issue.",
                0, 1, 0, List.of(agentResult()));

        when(reviewEventStore.claim(anyString(), anyInt(), anyString(), any())).thenAnswer(invocation -> {
            calls.add("claim");
            return true;
        });
        when(scmClient.getMergeRequest(REPOSITORY_ID, MERGE_REQUEST_ID))
                .thenReturn(metadata(SOURCE_SHA));
        when(contextBuilder.build(any())).thenAnswer(invocation -> {
            calls.add("context");
            return context;
        });
        when(staticAnalysisTool.analyze(any())).thenAnswer(invocation -> {
            calls.add("static-analysis");
            return new ToolExecutionResult(ToolExecutionStatus.SUCCESS,
                    List.of(toolFinding()), List.of("tool diagnostic"), Duration.ZERO);
        });
        when(orchestrator.orchestrate(any(), anyList())).thenAnswer(invocation -> {
            calls.add("orchestration");
            return new OrchestrationResult(List.of(agentResult()),
                    List.of(new AgentExecutionStatus("security", "SUCCESS", "1 findings")));
        });
        when(falsePositiveFilter.filter(anyList())).thenAnswer(invocation -> {
            calls.add("memory-filter");
            return invocation.getArgument(0);
        });
        when(resultAggregator.aggregate(anyList(), anyString())).thenAnswer(invocation -> {
            calls.add("aggregation");
            return aggregatedReport;
        });
        when(reportGenerator.generateMarkdown(any())).thenAnswer(invocation -> {
            calls.add("report");
            return "# report";
        });
        when(commentPublisher.publish(any(), any(), anyString())).thenAnswer(invocation -> {
            calls.add("publish");
            return new CommentPublication(77L, List.of());
        });
        org.mockito.Mockito.doAnswer(invocation -> {
            calls.add("succeeded");
            return null;
        }).when(reviewEventStore).markSucceeded(anyString(), anyInt(), anyString(), any(), anyString());
        org.mockito.Mockito.doAnswer(invocation -> {
            calls.add("failed");
            return null;
        }).when(reviewEventStore).markFailed(anyString(), anyInt(), anyString(), anyString());
        org.mockito.Mockito.doAnswer(invocation -> {
            calls.add("stale");
            return null;
        }).when(reviewEventStore).markStale(anyString(), anyInt(), anyString());
    }

    @Test
    void pipelineRunsStepsInExactOrderAndEnrichesTask() {
        AtomicInteger metadataCalls = new AtomicInteger();
        when(scmClient.getMergeRequest(REPOSITORY_ID, MERGE_REQUEST_ID)).thenAnswer(invocation -> {
            int call = metadataCalls.incrementAndGet();
            calls.add(call == 1 ? "target-sha" : "head-check");
            return metadata(SOURCE_SHA);
        });

        ReviewExecutionResult result = service.handle(event);

        assertEquals(List.of(
                "claim", "target-sha", "context", "static-analysis", "orchestration",
                "memory-filter", "aggregation", "report", "head-check", "publish", "succeeded"),
                calls);
        assertNotNull(result.report());
        assertEquals(1, result.agentStatuses().size());
        assertEquals("SUCCESS", result.agentStatuses().getFirst().status());

        ArgumentCaptor<ReviewTask> taskCaptor = ArgumentCaptor.forClass(ReviewTask.class);
        verify(contextBuilder).build(taskCaptor.capture());
        assertEquals(TARGET_SHA, taskCaptor.getValue().targetSha(),
                "targetSha must be resolved from the merge request before context building");
        verify(reviewEventStore).markSucceeded(eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), eq(SOURCE_SHA), eq(77L), anyString());
    }

    @Test
    void claimRejectedShortCircuitsWithoutPipelineOrPublish() {
        when(reviewEventStore.claim(anyString(), anyInt(), anyString(), any())).thenAnswer(invocation -> {
            calls.add("claim");
            return false;
        });

        ReviewExecutionResult result = service.handle(event);

        assertNull(result.report());
        assertFalse(result.diagnostics().isEmpty());
        assertTrue(result.diagnostics().getFirst().contains("rejected"));
        verifyNoInteractions(contextBuilder, staticAnalysisTool, orchestrator,
                falsePositiveFilter, resultAggregator, reportGenerator, commentPublisher);
        verify(reviewEventStore, never()).markSucceeded(anyString(), anyInt(), anyString(), any(), anyString());
        verify(reviewEventStore, never()).markFailed(anyString(), anyInt(), anyString(), anyString());
        verify(reviewEventStore, never()).markStale(anyString(), anyInt(), anyString());
    }

    @Test
    void claimPassesCurrentHeadSupplierToEventStore() {
        service.handle(event);

        ArgumentCaptor<Supplier<String>> claimSupplier = ArgumentCaptor.forClass(Supplier.class);
        verify(reviewEventStore).claim(org.mockito.ArgumentMatchers.eq(REPOSITORY_ID),
                org.mockito.ArgumentMatchers.eq(MERGE_REQUEST_ID),
                org.mockito.ArgumentMatchers.eq(SOURCE_SHA), claimSupplier.capture());
        assertEquals(SOURCE_SHA, claimSupplier.getValue().get(),
                "claim must verify the current merge request head through the SCM port");
    }

    @Test
    void staleHeadMarksStaleAndNeverPublishes() {
        AtomicInteger metadataCalls = new AtomicInteger();
        when(scmClient.getMergeRequest(REPOSITORY_ID, MERGE_REQUEST_ID)).thenAnswer(invocation ->
                metadata(metadataCalls.incrementAndGet() == 1 ? SOURCE_SHA : "newer-sha"));

        ReviewExecutionResult result = service.handle(event);

        assertNotNull(result.report(), "the generated report must be returned even when stale");
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("stale")));
        verify(reviewEventStore).markStale(REPOSITORY_ID, MERGE_REQUEST_ID, SOURCE_SHA);
        verify(commentPublisher, never()).publish(any(), any(), anyString());
        verify(reviewEventStore, never()).markSucceeded(anyString(), anyInt(), anyString(), any(), anyString());
        assertTrue(Files.notExists(tempDir), "workspace cleanup must still run");
    }

    @Test
    void pipelineExceptionMarksFailedAndDoesNotThrow() {
        when(contextBuilder.build(any())).thenThrow(new IllegalStateException("context boom"));

        ReviewExecutionResult result = service.handle(event);

        assertNull(result.report());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("context boom")));
        verify(reviewEventStore).markFailed(eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), eq(SOURCE_SHA),
                contains("context boom"));
        verify(commentPublisher, never()).publish(any(), any(), anyString());
        verify(reviewEventStore, never()).markSucceeded(anyString(), anyInt(), anyString(), any(), anyString());
    }

    @Test
    void workspaceCleanupRunsInFinallyWhenOrchestrationFails() {
        when(orchestrator.orchestrate(any(), anyList()))
                .thenThrow(new IllegalStateException("orchestration boom"));
        assertTrue(Files.isDirectory(tempDir));

        ReviewExecutionResult result = service.handle(event);

        assertTrue(Files.notExists(tempDir), "workspace must be deleted in finally");
        assertNull(result.report());
        verify(reviewEventStore).markFailed(eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), eq(SOURCE_SHA),
                contains("orchestration boom"));
    }

    @Test
    void memoryFilterFailureKeepsReportAndContinuesToPublish() {
        when(falsePositiveFilter.filter(anyList()))
                .thenThrow(new IllegalStateException("memory down"));

        ReviewExecutionResult result = service.handle(event);

        assertNotNull(result.report(), "memory failure must not discard the generated report");
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("memory down")));
        verify(commentPublisher).publish(any(), any(), anyString());
        verify(reviewEventStore).markSucceeded(eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), eq(SOURCE_SHA), eq(77L), anyString());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReviewResult>> aggregatedCaptor = ArgumentCaptor.forClass(List.class);
        verify(resultAggregator).aggregate(aggregatedCaptor.capture(), anyString());
        assertEquals(2, aggregatedCaptor.getValue().size(),
                "agent and tool findings must be merged before aggregation");
    }

    @Test
    void publishFailureKeepsReportAndMarksFailed() {
        when(commentPublisher.publish(any(), any(), anyString()))
                .thenThrow(new IllegalStateException("publish down"));

        ReviewExecutionResult result = service.handle(event);

        assertNotNull(result.report(), "publish failure must not discard the generated report");
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("publish down")));
        verify(reviewEventStore).markFailed(eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), eq(SOURCE_SHA),
                contains("publish down"));
        verify(reviewEventStore, never()).markSucceeded(anyString(), anyInt(), anyString(), any(), anyString());
        assertTrue(Files.notExists(tempDir), "workspace cleanup must still run");
    }

    @Test
    void toolFindingsOnUnchangedFilesStayDiagnosticsOnly() {
        when(staticAnalysisTool.analyze(any())).thenAnswer(invocation -> {
            calls.add("static-analysis");
            return new ToolExecutionResult(ToolExecutionStatus.SUCCESS,
                    List.of(toolFinding(), fileLevelToolFinding(), new ToolFinding("checkstyle", "UnusedImport",
                            ReviewSeverity.MINOR, "style", "other/Unrelated.java", 2, 2, "unused")),
                    List.of(), Duration.ZERO);
        });

        ReviewExecutionResult result = service.handle(event);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReviewResult>> aggregatedCaptor = ArgumentCaptor.forClass(List.class);
        verify(resultAggregator).aggregate(aggregatedCaptor.capture(), anyString());
        assertEquals(3, aggregatedCaptor.getValue().size(),
                "only changed-file tool findings may be merged");
        assertTrue(aggregatedCaptor.getValue().stream().anyMatch(r -> "checkstyle".equals(r.agentId())
                        && r.positionType() == PositionType.NEW
                        && r.newLineStart() == 5 && r.newLineEnd() == 5),
                "line-level findings keep the tool name and new-line range");
        assertTrue(aggregatedCaptor.getValue().stream().anyMatch(r -> "spotbugs".equals(r.agentId())
                        && r.positionType() == PositionType.FILE),
                "findings without a line become file-level results");
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("Unchanged") || d.contains("unchanged")));
    }

    @Test
    void orchestrationReceivesToolFindingsThroughReviewInput() {
        service.handle(event);

        ArgumentCaptor<ReviewInput> inputCaptor = ArgumentCaptor.forClass(ReviewInput.class);
        verify(orchestrator).orchestrate(inputCaptor.capture(), anyList());
        assertEquals(1, inputCaptor.getValue().staticAnalysis().findings().size());
        assertEquals("checkstyle", inputCaptor.getValue().staticAnalysis().findings().getFirst().tool());
    }

    @Test
    void reviewFailureFromReviewResultValidatorStaysAStatusNotASentinel() {
        // Guard: the service must forward the orchestrator statuses untouched so a
        // run whose findings were all rejected remains distinguishable from a clean run.
        when(orchestrator.orchestrate(any(), anyList())).thenReturn(new OrchestrationResult(
                List.of(),
                List.of(new AgentExecutionStatus("security", "SUCCESS", "0 findings; 2 rejected"))));

        ReviewExecutionResult result = service.handle(event);

        assertEquals(1, result.agentStatuses().size());
        assertTrue(result.agentStatuses().getFirst().diagnostic().contains("rejected"));
        verify(resultAggregator).aggregate(anyList(), anyString());
    }

    private ReviewResult agentResult() {
        return new ReviewResult("security", ReviewSeverity.MAJOR, "sql-injection", FILE_PATH,
                PositionType.NEW, 0, 0, 5, 5, "SQL Injection", "unsafe query", "use parameters");
    }

    private ToolFinding toolFinding() {
        return new ToolFinding("checkstyle", "SQL_INJECTION", ReviewSeverity.MAJOR,
                "sql-injection", FILE_PATH, 5, 5, "unsafe query");
    }

    private ToolFinding fileLevelToolFinding() {
        return new ToolFinding("spotbugs", "EI_EXPOSE_REP", ReviewSeverity.MINOR,
                "encapsulation", FILE_PATH, 0, 0, "exposes internal representation");
    }

    private MergeRequestMetadata metadata(String sourceSha) {
        return new MergeRequestMetadata("gitlab", REPOSITORY_ID, REPOSITORY_PATH, MERGE_REQUEST_ID,
                "Title", "Description", "feature", "main", sourceSha, TARGET_SHA);
    }
}
