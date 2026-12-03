package com.ai.code.review.orchestration;

import com.ai.code.review.contract.ReviewAgent;
import com.ai.code.review.aggregation.ResultAggregator;
import com.ai.code.review.context.ContextBuilder;
import com.ai.code.review.memory.FalsePositiveFilter;
import com.ai.code.review.contract.AggregatedReport;
import com.ai.code.review.contract.CodeContext;
import com.ai.code.review.contract.CommentPublisher;
import com.ai.code.review.contract.OrchestrationResult;
import com.ai.code.review.contract.ReviewInput;
import com.ai.code.review.contract.ReviewResult;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.StaticAnalysisReport;
import com.ai.code.review.contract.ToolExecutionStatus;
import com.ai.code.review.report.ReportGenerator;
import com.ai.code.review.contract.TriggerEvent;
import com.ai.code.review.contract.ReviewTaskEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

@Component
public class ReviewTaskEventListener {

    private static final Logger log = LoggerFactory.getLogger(ReviewTaskEventListener.class);

    private final ContextBuilder contextBuilder;
    private final OrchestratorAgent orchestrator;
    private final List<ReviewAgent> agents;
    private final ResultAggregator resultAggregator;
    private final ReportGenerator reportGenerator;
    private final CommentPublisher commentPublisher;
    private final FalsePositiveFilter falsePositiveFilter;

    public ReviewTaskEventListener(ContextBuilder contextBuilder,
                                   OrchestratorAgent orchestrator,
                                   List<ReviewAgent> agents,
                                   ResultAggregator resultAggregator,
                                   ReportGenerator reportGenerator,
                                   CommentPublisher commentPublisher,
                                   FalsePositiveFilter falsePositiveFilter) {
        this.contextBuilder = contextBuilder;
        this.orchestrator = orchestrator;
        this.agents = agents;
        this.resultAggregator = resultAggregator;
        this.reportGenerator = reportGenerator;
        this.commentPublisher = commentPublisher;
        this.falsePositiveFilter = falsePositiveFilter;
    }

    @EventListener
    @Async
    public void handleReviewTaskEvent(ReviewTaskEvent event) {
        ReviewTask task = event.getReviewTask();
        if (task == null) {
            log.warn("Received ReviewTaskEvent with null task");
            return;
        }

        log.info("Processing ReviewTaskEvent for {} (repo: {}, trigger: {})",
                task.prId(), task.repositoryPath(), task.triggerEvent());        try {
            CodeContext context = contextBuilder.build(task);

            // Static analysis is wired into the pipeline in Task 8.
            StaticAnalysisReport noStaticAnalysis = new StaticAnalysisReport(
                    ToolExecutionStatus.UNSUPPORTED, List.of(),
                    List.of("static analysis not run in this path"), Duration.ZERO);
            OrchestrationResult orchestration = orchestrator.orchestrate(
                    new ReviewInput(context, noStaticAnalysis), agents);
            List<ReviewResult> results = orchestration.results();

            log.info("Review complete for {}. {} agents produced {} results.",
                    task.prId(), agents.size(), results.size());

            for (ReviewResult result : results) {
                log.info("  [{}][{}] {} - {}:{}: {}",
                        result.severity(),
                        result.category(),
                        result.filePath(),
                        result.lineStart(),
                        result.lineEnd(),
                        result.title());
            }

            int preFilterCount = results.size();
            results = falsePositiveFilter.filter(results);
            log.info("False-positive filtering: {} results reduced to {} for PR {}",
                    preFilterCount, results.size(), task.prId());

            AggregatedReport aggregatedReport = resultAggregator.aggregate(results, task.prId());

            String markdownReport = reportGenerator.generateMarkdown(aggregatedReport);

            log.info("Generated report for {}:\n{}", task.prId(), markdownReport);

            if (task.mergeRequestId() == 0) {
                // Push events carry no MR id; save the report locally.
                savePushReport(task, markdownReport);
            } else {
                commentPublisher.publish(task, aggregatedReport, markdownReport);
            }

        } catch (Exception e) {
            log.error("Review orchestration failed for {}: {}", task.prId(), e.getMessage(), e);
        }
    }

    /**
     * Save push-triggered review report to local file system.
     */
    private void savePushReport(ReviewTask task, String markdownReport) {
        try {
            String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
            String safeName = task.repositoryPath().replace("/", "_");
            String filename = "review-" + safeName + "-" + timestamp + ".md";
            Path reportsDir = Paths.get("reports");
            Files.createDirectories(reportsDir);
            Path reportFile = reportsDir.resolve(filename);
            Files.writeString(reportFile, markdownReport);
            log.info("Push review report saved to: {}", reportFile.toAbsolutePath());
        } catch (Exception e) {
            log.error("Failed to save push review report for {}: {}", task.prId(), e.getMessage(), e);
        }
    }
}
