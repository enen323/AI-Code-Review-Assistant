package com.ai.code.review.report;

import com.ai.code.review.contract.AggregatedReport;
import com.ai.code.review.contract.CommentPublication;
import com.ai.code.review.contract.CommentPublisher;
import com.ai.code.review.contract.LineComment;
import com.ai.code.review.contract.PositionType;
import com.ai.code.review.contract.ReviewResult;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ScmClient;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Publishes an aggregated review to the merge request through the
 * provider-neutral {@link ScmClient} port.
 */
@Component
public class ScmCommentPublisher implements CommentPublisher {

    private final ScmClient scmClient;
    private final ReportGenerator reportGenerator;

    public ScmCommentPublisher(ScmClient scmClient, ReportGenerator reportGenerator) {
        this.scmClient = scmClient;
        this.reportGenerator = reportGenerator;
    }

    @Override
    public CommentPublication publish(ReviewTask task, AggregatedReport report, String markdown) {
        String marker = summaryMarker(task);
        String summaryMarkdown = (markdown == null || markdown.isBlank())
                ? reportGenerator.generateMarkdown(report)
                : markdown;
        // The summary body embeds the marker so findCommentByMarker can locate it.
        String body = summaryMarkdown + "\n\n<!-- " + marker + " -->";

        Long summaryCommentId = scmClient.publishSummaryComment(
                task.repositoryId(), task.mergeRequestId(), body, null, marker);

        for (ReviewResult result : report.results()) {
            LineComment comment = toLineComment(result);
            scmClient.publishLineComment(
                    task.repositoryId(), task.mergeRequestId(), comment, findingKey(result, comment));
        }

        // shortcut: publishLineComment returns void in this contract version, so
        // lineComments stays empty. Task 10 extends the contract to surface ids.
        return new CommentPublication(summaryCommentId, List.of());
    }

    private LineComment toLineComment(ReviewResult result) {
        PositionType positionType = result.positionType() == null
                ? PositionType.FILE : result.positionType();
        int oldLine = 0;
        int newLine = 0;

        if (positionType == PositionType.OLD) {
            oldLine = result.oldLineStart();
            if (oldLine <= 0) {
                positionType = PositionType.FILE;
                oldLine = 0;
            }
        } else if (positionType == PositionType.NEW) {
            newLine = result.newLineStart();
            if (newLine <= 0) {
                positionType = PositionType.FILE;
                newLine = 0;
            }
        }

        return new LineComment(result.filePath(), positionType, oldLine, newLine,
                findingBody(result));
    }

    private String findingBody(ReviewResult result) {
        StringBuilder sb = new StringBuilder();
        sb.append("**").append(result.severity()).append("**");
        if (result.category() != null) {
            sb.append(" [").append(result.category()).append("]");
        }
        sb.append(": ").append(result.title()).append("\n\n");
        if (result.description() != null && !result.description().isBlank()) {
            sb.append(result.description()).append("\n\n");
        }
        if (result.suggestion() != null && !result.suggestion().isBlank()) {
            sb.append("**Suggestion:** ").append(result.suggestion());
        }
        return sb.toString();
    }

    private static String summaryMarker(ReviewTask task) {
        return "ai-code-review:" + task.prId() + ":" + task.sourceSha();
    }

    private static String findingKey(ReviewResult result, LineComment comment) {
        int line = comment.positionType() == PositionType.NEW ? comment.newLine()
                : comment.positionType() == PositionType.OLD ? comment.oldLine() : 0;
        return result.agentId() + ":" + result.filePath() + ":" + comment.positionType() + ":" + line;
    }
}
