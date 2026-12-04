package com.ai.code.review.application;

import com.ai.code.review.aggregation.ResultAggregator;
import com.ai.code.review.context.ContextBuilder;
import com.ai.code.review.context.SourceWorkspaceService;
import com.ai.code.review.contract.AgentExecutionStatus;
import com.ai.code.review.contract.AggregatedReport;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.CodeContext;
import com.ai.code.review.contract.CommentPublication;
import com.ai.code.review.contract.CommentPublisher;
import com.ai.code.review.contract.MergeRequestMetadata;
import com.ai.code.review.contract.OrchestrationResult;
import com.ai.code.review.contract.PositionType;
import com.ai.code.review.contract.ReviewAgent;
import com.ai.code.review.contract.ReviewEventStore;
import com.ai.code.review.contract.ReviewInput;
import com.ai.code.review.contract.ReviewResult;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ReviewTaskEvent;
import com.ai.code.review.contract.ScmClient;
import com.ai.code.review.contract.SourceWorkspace;
import com.ai.code.review.contract.StaticAnalysisReport;
import com.ai.code.review.contract.StaticAnalysisTool;
import com.ai.code.review.contract.ToolExecutionResult;
import com.ai.code.review.contract.ToolFinding;
import com.ai.code.review.memory.FalsePositiveFilter;
import com.ai.code.review.orchestration.OrchestratorAgent;
import com.ai.code.review.report.ReportGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * The single coordinator of the review use case.
 *
 * Pipeline order: claim (idempotency gate) → resolve target SHA → context →
 * static analysis → orchestration → merge tool findings → memory filter →
 * aggregation → report → re-check MR head → publish → mark success.
 */
@Service
public class ReviewApplicationService {

    private static final Logger log = LoggerFactory.getLogger(ReviewApplicationService.class);

    private final ScmClient scmClient;
    private final ReviewEventStore reviewEventStore;
    private final ContextBuilder contextBuilder;
    private final SourceWorkspaceService workspaceService;
    private final StaticAnalysisTool staticAnalysisTool;
    private final OrchestratorAgent orchestrator;
    private final List<ReviewAgent> agents;
    private final FalsePositiveFilter falsePositiveFilter;
    private final ResultAggregator resultAggregator;
    private final ReportGenerator reportGenerator;
    private final CommentPublisher commentPublisher;

    public ReviewApplicationService(ScmClient scmClient,
                                    ReviewEventStore reviewEventStore,
                                    ContextBuilder contextBuilder,
                                    SourceWorkspaceService workspaceService,
                                    StaticAnalysisTool staticAnalysisTool,
                                    OrchestratorAgent orchestrator,
                                    List<ReviewAgent> agents,
                                    FalsePositiveFilter falsePositiveFilter,
                                    ResultAggregator resultAggregator,
                                    ReportGenerator reportGenerator,
                                    CommentPublisher commentPublisher) {
        this.scmClient = scmClient;
        this.reviewEventStore = reviewEventStore;
        this.contextBuilder = contextBuilder;
        this.workspaceService = workspaceService;
        this.staticAnalysisTool = staticAnalysisTool;
        this.orchestrator = orchestrator;
        this.agents = List.copyOf(agents);
        this.falsePositiveFilter = falsePositiveFilter;
        this.resultAggregator = resultAggregator;
        this.reportGenerator = reportGenerator;
        this.commentPublisher = commentPublisher;
    }

    public ReviewExecutionResult handle(ReviewTaskEvent event) {
        List<String> diagnostics = new ArrayList<>();
        ReviewTask task = event == null ? null : event.getReviewTask();
        if (task == null) {
            diagnostics.add("review task event has no task");
            return new ReviewExecutionResult(null, List.of(), List.copyOf(diagnostics));
        }

        boolean claimed;
        try {
            claimed = reviewEventStore.claim(task.repositoryId(), task.mergeRequestId(), task.sourceSha(),
                    () -> scmClient.getMergeRequest(task.repositoryId(), task.mergeRequestId()).sourceSha());
        } catch (RuntimeException e) {
            diagnostics.add("failed to claim review event: " + e.getMessage());
            log.error("Failed to claim review event for {}: {}", task.prId(), e.getMessage(), e);
            return new ReviewExecutionResult(null, List.of(), List.copyOf(diagnostics));
        }
        if (!claimed) {
            String diagnostic = "review claim rejected for " + task.prId() + " at " + task.sourceSha()
                    + " (duplicate or stale)";
            log.info(diagnostic);
            diagnostics.add(diagnostic);
            return new ReviewExecutionResult(null, List.of(), List.copyOf(diagnostics));
        }

        SourceWorkspace workspace = null;
        AggregatedReport report = null;
        List<AgentExecutionStatus> statuses = List.of();
        try {
            MergeRequestMetadata metadata = scmClient.getMergeRequest(
                    task.repositoryId(), task.mergeRequestId());
            ReviewTask enrichedTask = enrich(task, metadata.targetSha());

            CodeContext context = contextBuilder.build(enrichedTask);
            workspace = context.sourceWorkspace();
            diagnostics.addAll(context.diagnostics());

            ToolExecutionResult toolResult = staticAnalysisTool.analyze(workspace);
            diagnostics.addAll(toolResult.diagnostics());
            StaticAnalysisReport staticAnalysis = new StaticAnalysisReport(
                    toolResult.status(), toolResult.findings(), toolResult.diagnostics(),
                    toolResult.duration());

            OrchestrationResult orchestration = orchestrator.orchestrate(
                    new ReviewInput(context, staticAnalysis), agents);
            statuses = orchestration.statuses();

            List<ReviewResult> merged = new ArrayList<>(orchestration.results());
            merged.addAll(convertToolFindings(toolResult.findings(), context.changedFiles(), diagnostics));

            List<ReviewResult> filtered = applyMemoryFilter(merged, diagnostics);
            report = resultAggregator.aggregate(filtered, enrichedTask.prId());
            String markdown = reportGenerator.generateMarkdown(report);

            String currentHead = scmClient.getMergeRequest(
                    task.repositoryId(), task.mergeRequestId()).sourceSha();
            if (!Objects.equals(currentHead, task.sourceSha())) {
                reviewEventStore.markStale(task.repositoryId(), task.mergeRequestId(), task.sourceSha());
                String diagnostic = "merge request head changed from " + task.sourceSha()
                        + " to " + currentHead + "; stale report discarded without publishing";
                diagnostics.add(diagnostic);
                log.warn("{} for {}", diagnostic, task.prId());
                return new ReviewExecutionResult(report, statuses, List.copyOf(diagnostics));
            }

            CommentPublication publication;
            try {
                publication = commentPublisher.publish(enrichedTask, report, markdown);
            } catch (RuntimeException e) {
                String diagnostic = "failed to publish review: " + e.getMessage();
                diagnostics.add(diagnostic);
                log.error("Failed to publish review for {}: {}", task.prId(), e.getMessage(), e);
                reviewEventStore.markFailed(task.repositoryId(), task.mergeRequestId(),
                        task.sourceSha(), diagnostic);
                return new ReviewExecutionResult(report, statuses, List.copyOf(diagnostics));
            }

            reviewEventStore.markSucceeded(task.repositoryId(), task.mergeRequestId(), task.sourceSha(),
                    publication == null ? null : publication.summaryCommentId(),
                    successDiagnostic(report, statuses));
            return new ReviewExecutionResult(report, statuses, List.copyOf(diagnostics));
        } catch (RuntimeException e) {
            String diagnostic = "review pipeline failed: " + e.getMessage();
            diagnostics.add(diagnostic);
            log.error("Review pipeline failed for {}: {}", task.prId(), e.getMessage(), e);
            reviewEventStore.markFailed(task.repositoryId(), task.mergeRequestId(),
                    task.sourceSha(), diagnostic);
            return new ReviewExecutionResult(report, statuses, List.copyOf(diagnostics));
        } finally {
            cleanup(workspace);
        }
    }

    private void cleanup(SourceWorkspace workspace) {
        try {
            workspaceService.cleanup(workspace);
        } catch (RuntimeException e) {
            log.warn("Failed to clean up review workspace: {}", e.getMessage());
        }
    }

    private List<ReviewResult> applyMemoryFilter(List<ReviewResult> results, List<String> diagnostics) {
        try {
            return falsePositiveFilter.filter(results);
        } catch (RuntimeException e) {
            String diagnostic = "false-positive filtering failed: " + e.getMessage();
            diagnostics.add(diagnostic);
            log.error("False-positive filtering failed; keeping unfiltered findings: {}", e.getMessage(), e);
            return results;
        }
    }

    /**
     * Keeps only tool findings that map to a changed file and converts them to
     * trusted {@link ReviewResult}s. Unchanged-file findings remain diagnostics.
     */
    private List<ReviewResult> convertToolFindings(List<ToolFinding> findings,
                                                   List<ChangedFile> changedFiles,
                                                   List<String> diagnostics) {
        List<ReviewResult> converted = new ArrayList<>();
        if (findings == null) {
            return converted;
        }
        List<ChangedFile> files = changedFiles == null ? List.of() : changedFiles;
        for (ToolFinding finding : findings) {
            if (finding == null || finding.filePath() == null || finding.filePath().isBlank()) {
                diagnostics.add("static finding without a file path ignored");
                continue;
            }
            String filePath = canonicalChangedPath(finding.filePath(), files, diagnostics);
            if (filePath == null) {
                continue;
            }
            PositionType positionType = finding.lineStart() > 0 ? PositionType.NEW : PositionType.FILE;
            converted.add(new ReviewResult(
                    finding.tool(), finding.severity(), finding.category(), filePath,
                    positionType, 0, 0, finding.lineStart(), finding.lineEnd(),
                    finding.ruleId(), finding.message(), null));
        }
        return converted;
    }

    private String canonicalChangedPath(String findingPath, List<ChangedFile> changedFiles,
                                        List<String> diagnostics) {
        String normalized = findingPath.replace('\\', '/');
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        for (ChangedFile file : changedFiles) {
            if (file.newPath() != null) {
                candidates.add(file.newPath());
            }
            if (file.oldPath() != null) {
                candidates.add(file.oldPath());
            }
        }
        if (candidates.contains(normalized)) {
            return normalized;
        }
        List<String> suffixMatches = candidates.stream()
                .filter(path -> path.endsWith("/" + normalized))
                .toList();
        if (suffixMatches.size() == 1) {
            return suffixMatches.getFirst();
        }
        if (suffixMatches.size() > 1) {
            diagnostics.add("ambiguous static finding path ignored: " + findingPath
                    + " matches " + suffixMatches);
        } else {
            diagnostics.add("static finding on unchanged file ignored: " + findingPath);
        }
        return null;
    }

    private static ReviewTask enrich(ReviewTask task, String targetSha) {
        if (targetSha == null || targetSha.equals(task.targetSha())) {
            return task;
        }
        return new ReviewTask(
                task.provider(),
                task.repositoryId(),
                task.repositoryPath(),
                task.mergeRequestId(),
                task.title(),
                task.description(),
                task.sourceBranch(),
                task.targetBranch(),
                task.sourceSha(),
                targetSha,
                task.triggerEvent());
    }

    private static String successDiagnostic(AggregatedReport report,
                                            List<AgentExecutionStatus> statuses) {
        long failed = statuses.stream().filter(status -> "FAILED".equals(status.status())).count();
        return statuses.size() + " agents, " + failed + " failed; "
                + report.results().size() + " findings reported";
    }
}
