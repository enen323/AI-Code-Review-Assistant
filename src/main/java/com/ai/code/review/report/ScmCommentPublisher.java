package com.ai.code.review.report;

import com.ai.code.review.contract.AggregatedReport;
import com.ai.code.review.contract.CommentPublication;
import com.ai.code.review.contract.CommentPublicationStore;
import com.ai.code.review.contract.CommentPublisher;
import com.ai.code.review.contract.LineComment;
import com.ai.code.review.contract.PositionType;
import com.ai.code.review.contract.PublishedComment;
import com.ai.code.review.contract.ReviewResult;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ScmClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Publishes an aggregated review to the merge request through the
 * provider-neutral {@link ScmClient} port.
 *
 * <p>The summary comment is one per merge request and is updated in place: it
 * carries the stable marker {@code ai-code-review:<prId>:summary}, which is
 * looked up when no summary id is known. Line comments are idempotent per
 * source SHA: each finding is recorded in {@link CommentPublicationStore} and
 * never posted twice for the same SHA.</p>
 */
@Component
public class ScmCommentPublisher implements CommentPublisher {

    private static final String MARKER_PREFIX = "ai-code-review:";

    private final ScmClient scmClient;
    private final ReportGenerator reportGenerator;
    private final CommentPublicationStore commentPublicationStore;

    public ScmCommentPublisher(ScmClient scmClient, ReportGenerator reportGenerator,
                               CommentPublicationStore commentPublicationStore) {
        this.scmClient = scmClient;
        this.reportGenerator = reportGenerator;
        this.commentPublicationStore = commentPublicationStore;
    }

    @Override
    public CommentPublication publish(ReviewTask task, AggregatedReport report, String markdown) {
        String summaryMarker = summaryMarker(task);
        Long existingSummaryId = findExistingSummaryId(task, summaryMarker);
        String summaryMarkdown = (markdown == null || markdown.isBlank())
                ? reportGenerator.generateMarkdown(report)
                : markdown;
        // The summary body embeds the marker so findCommentByMarker can locate it.
        String body = summaryMarkdown + "\n\n<!-- " + summaryMarker + " -->";

        Long summaryCommentId = scmClient.publishSummaryComment(
                task.repositoryId(), task.mergeRequestId(), body, existingSummaryId, summaryMarker);

        Map<String, PublishedComment> alreadyPublished = commentPublicationStore
                .findPublished(task.repositoryId(), task.mergeRequestId(), task.sourceSha()).stream()
                .collect(Collectors.toMap(PublishedComment::findingKey, comment -> comment,
                        (first, second) -> first));

        List<PublishedComment> lineComments = new ArrayList<>();
        for (ReviewResult result : report.results()) {
            LineComment comment = toLineComment(result);
            String findingKey = findingKey(result, comment);
            PublishedComment published = alreadyPublished.get(findingKey);
            if (published != null) {
                lineComments.add(published);
                continue;
            }
            lineComments.add(publishFinding(task, findingKey, findingMarker(task, findingKey), comment));
        }
        return new CommentPublication(summaryCommentId, lineComments);
    }

    private Long findExistingSummaryId(ReviewTask task, String summaryMarker) {
        return scmClient.findCommentByMarker(task.repositoryId(), task.mergeRequestId(), summaryMarker)
                .map(PublishedComment::noteId)
                .map(ScmCommentPublisher::parseId)
                .orElse(null);
    }

    private PublishedComment publishFinding(ReviewTask task, String findingKey, String marker,
                                            LineComment comment) {
        PositionType publishedPosition = comment.positionType();
        PublishedComment created;
        try {
            created = scmClient.publishLineComment(
                    task.repositoryId(), task.mergeRequestId(), comment, marker);
        } catch (RuntimeException failure) {
            Optional<PublishedComment> alreadyPublished = scmClient.findCommentByMarker(
                    task.repositoryId(), task.mergeRequestId(), marker);
            if (alreadyPublished.isPresent()) {
                created = alreadyPublished.get();
            } else if (comment.positionType() == PositionType.FILE) {
                throw failure;
            } else {
                // shortcut: one blind file-level retry; no diff introspection to confirm the
                // rejected position is outside the current diff, and no distinction between a
                // rejected position and a transport failure. Upgrade when GitLab exposes a
                // machine-readable position error.
                LineComment fileComment = new LineComment(
                        comment.filePath(), PositionType.FILE, 0, 0, comment.body());
                created = scmClient.publishLineComment(
                        task.repositoryId(), task.mergeRequestId(), fileComment, marker);
                publishedPosition = PositionType.FILE;
            }
        }

        String kind = publishedPosition == PositionType.FILE ? "file" : "line";
        PublishedComment recorded = new PublishedComment(task.repositoryId(), task.mergeRequestId(),
                task.sourceSha(), findingKey, kind, created.discussionId(), created.noteId());
        commentPublicationStore.markPublished(recorded);
        return recorded;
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
        return MARKER_PREFIX + task.prId() + ":summary";
    }

    private static String findingMarker(ReviewTask task, String findingKey) {
        return MARKER_PREFIX + task.prId() + ":" + task.sourceSha() + ":" + findingKey;
    }

    private static Long parseId(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(id);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String findingKey(ReviewResult result, LineComment comment) {
        int line = comment.positionType() == PositionType.NEW ? comment.newLine()
                : comment.positionType() == PositionType.OLD ? comment.oldLine() : 0;
        int endLine = switch (comment.positionType()) {
            case NEW -> result.newLineEnd();
            case OLD -> result.oldLineEnd();
            case FILE -> 0;
        };
        // Category and the position's end line are part of the key so it is at least as
        // discriminating as ResultAggregator's dedupe key. Without them, distinct
        // findings on the same start line (or several line-less FILE findings) collapse
        // to one marker and the later finding can be lost or mis-recorded.
        return result.agentId() + ":" + result.filePath() + ":" + comment.positionType() + ":" + line
                + ":" + (result.category() != null ? result.category() : "")
                + ":" + endLine;
    }
}
