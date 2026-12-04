package com.ai.code.review.report;

import com.ai.code.review.contract.AggregatedReport;
import com.ai.code.review.contract.CommentPublication;
import com.ai.code.review.contract.CommentPublicationStore;
import com.ai.code.review.contract.LineComment;
import com.ai.code.review.contract.PositionType;
import com.ai.code.review.contract.PublishedComment;
import com.ai.code.review.contract.ReviewResult;
import com.ai.code.review.contract.ReviewSeverity;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ScmClient;
import com.ai.code.review.contract.TriggerEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link ScmCommentPublisher}: stable summary marker, per-SHA
 * line-comment idempotency, ambiguous-timeout marker recovery, and the
 * file-level position fallback.
 */
class ScmCommentPublisherTest {

    private static final String REPOSITORY_ID = "123";
    private static final int MERGE_REQUEST_ID = 42;
    private static final String SHA = "source-sha";
    private static final String SUMMARY_MARKER = "ai-code-review:group/project#42:summary";

    private ScmClient scmClient;
    private InMemoryCommentPublicationStore publicationStore;
    private ScmCommentPublisher publisher;

    private ReviewTask task;
    private AggregatedReport report;

    @BeforeEach
    void setUp() {
        scmClient = mock(ScmClient.class);
        publicationStore = new InMemoryCommentPublicationStore();
        publisher = new ScmCommentPublisher(scmClient, mock(ReportGenerator.class), publicationStore);

        task = task(SHA);
        report = report();
    }

    @Test
    void publishesStableSummaryMarkerAndOneLineCommentPerFinding() {
        when(scmClient.publishSummaryComment(anyString(), anyInt(), anyString(), any(), anyString()))
                .thenReturn(100L);
        stubSuccessfulLinePublishing();

        CommentPublication publication = publisher.publish(task, report, "## Review Summary");

        ArgumentCaptor<String> bodyCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> markerCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmClient, times(1)).publishSummaryComment(
                eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), bodyCaptor.capture(), any(), markerCaptor.capture());

        assertEquals(SUMMARY_MARKER, markerCaptor.getValue());
        assertTrue(bodyCaptor.getValue().contains("## Review Summary"));
        assertTrue(bodyCaptor.getValue().contains(SUMMARY_MARKER));

        ArgumentCaptor<String> findingMarkerCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmClient, times(3)).publishLineComment(
                eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), any(LineComment.class), findingMarkerCaptor.capture());
        assertEquals(List.of(
                        "ai-code-review:group/project#42:source-sha:security:UserService.java:NEW:42:SQL_INJECTION:45",
                        "ai-code-review:group/project#42:source-sha:logic:Config.java:OLD:10:NULL_CHECK:10",
                        "ai-code-review:group/project#42:source-sha:code-style:App.java:FILE:0:NAMING:0"),
                findingMarkerCaptor.getAllValues());

        assertEquals(100L, publication.summaryCommentId());
        assertEquals(3, publication.lineComments().size());
        assertEquals(3, publicationStore.findPublished(REPOSITORY_ID, MERGE_REQUEST_ID, SHA).size());
    }

    @Test
    void duplicateSameShaIsANoOpForLineComments() {
        when(scmClient.findCommentByMarker(REPOSITORY_ID, MERGE_REQUEST_ID, SUMMARY_MARKER))
                .thenReturn(Optional.of(new PublishedComment(REPOSITORY_ID, MERGE_REQUEST_ID, SHA,
                        SUMMARY_MARKER, "summary", null, "55")));
        seedAllFindingsAsPublished(SHA);

        publisher.publish(task, report, "## Review Summary");

        verify(scmClient, times(1)).publishSummaryComment(
                eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), anyString(), eq(55L), eq(SUMMARY_MARKER));
        verify(scmClient, never()).publishLineComment(anyString(), anyInt(), any(), anyString());
        assertEquals(3, publicationStore.findPublished(REPOSITORY_ID, MERGE_REQUEST_ID, SHA).size());
    }

    @Test
    void newShaUpdatesExistingSummaryInsteadOfCreatingAnother() {
        when(scmClient.findCommentByMarker(REPOSITORY_ID, MERGE_REQUEST_ID, SUMMARY_MARKER))
                .thenReturn(Optional.of(new PublishedComment(REPOSITORY_ID, MERGE_REQUEST_ID, "old-sha",
                        SUMMARY_MARKER, "summary", null, "55")));
        stubSuccessfulLinePublishing();

        publisher.publish(task("sha-b"), report, "## Review Summary");

        verify(scmClient, times(1)).publishSummaryComment(
                eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), anyString(), eq(55L), eq(SUMMARY_MARKER));
    }

    @Test
    void resumeSkipsFindingsAlreadyRecordedForTheSameSha() {
        stubSuccessfulLinePublishing();
        publicationStore.markPublished(published("sha-b", "security:UserService.java:NEW:42:SQL_INJECTION:45", "line", "d1", "n1"));

        publisher.publish(task("sha-b"), report, "## Review Summary");

        ArgumentCaptor<String> markerCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmClient, times(2)).publishLineComment(
                eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), any(LineComment.class), markerCaptor.capture());
        assertEquals(List.of(
                        "ai-code-review:group/project#42:sha-b:logic:Config.java:OLD:10:NULL_CHECK:10",
                        "ai-code-review:group/project#42:sha-b:code-style:App.java:FILE:0:NAMING:0"),
                markerCaptor.getAllValues());
        assertEquals(3, publicationStore.findPublished(REPOSITORY_ID, MERGE_REQUEST_ID, "sha-b").size());
    }

    @Test
    void retryAfterFailurePublishesOnlyRemainingFindings() {
        AtomicBoolean failLogic = new AtomicBoolean(true);
        when(scmClient.publishLineComment(anyString(), anyInt(), any(LineComment.class), anyString()))
                .thenAnswer(invocation -> {
                    String marker = invocation.getArgument(3);
                    if (failLogic.get() && marker.contains(":logic:")) {
                        throw new IllegalStateException("GitLab API POST failed: HTTP 500");
                    }
                    return publishedComment(invocation.getArgument(0), invocation.getArgument(1), marker);
                });

        assertThrows(IllegalStateException.class,
                () -> publisher.publish(task, report, "## Review Summary"));
        assertEquals(1, publicationStore.findPublished(REPOSITORY_ID, MERGE_REQUEST_ID, SHA).size(),
                "the first finding must stay recorded after the failure");

        failLogic.set(false);
        clearInvocations(scmClient);
        publisher.publish(task, report, "## Review Summary");

        ArgumentCaptor<String> markerCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmClient, times(2)).publishLineComment(
                eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), any(LineComment.class), markerCaptor.capture());
        assertEquals(List.of(
                        "ai-code-review:group/project#42:source-sha:logic:Config.java:OLD:10:NULL_CHECK:10",
                        "ai-code-review:group/project#42:source-sha:code-style:App.java:FILE:0:NAMING:0"),
                markerCaptor.getAllValues());
        assertEquals(3, publicationStore.findPublished(REPOSITORY_ID, MERGE_REQUEST_ID, SHA).size());
    }

    @Test
    void ambiguousFailureFoundByMarkerIsRecordedWithoutReposting() {
        AtomicBoolean firstAttempt = new AtomicBoolean(true);
        when(scmClient.publishLineComment(anyString(), anyInt(), any(LineComment.class), anyString()))
                .thenAnswer(invocation -> {
                    String marker = invocation.getArgument(3);
                    if (marker.contains(":security:") && firstAttempt.getAndSet(false)) {
                        throw new IllegalStateException("GitLab API call failed: request timed out");
                    }
                    return publishedComment(invocation.getArgument(0), invocation.getArgument(1), marker);
                });
        when(scmClient.findCommentByMarker(eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), contains(":security:")))
                .thenReturn(Optional.of(new PublishedComment(REPOSITORY_ID, MERGE_REQUEST_ID, SHA,
                        "found", "line", "disc-1", "777")));

        publisher.publish(task, report, "## Review Summary");

        verify(scmClient, times(3)).publishLineComment(
                eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), any(LineComment.class), anyString());
        PublishedComment recovered = publicationStore.findPublished(REPOSITORY_ID, MERGE_REQUEST_ID, SHA)
                .stream().filter(c -> c.findingKey().startsWith("security:"))
                .findFirst().orElseThrow();
        assertEquals("disc-1", recovered.discussionId());
        assertEquals("777", recovered.noteId());
    }

    @Test
    void rejectedPositionFallsBackToFileLevelComment() {
        when(scmClient.publishLineComment(anyString(), anyInt(), any(LineComment.class), anyString()))
                .thenAnswer(invocation -> {
                    LineComment comment = invocation.getArgument(2);
                    if (comment.positionType() != PositionType.FILE
                            && "UserService.java".equals(comment.filePath())) {
                        throw new IllegalStateException("GitLab API POST failed: HTTP 400");
                    }
                    return publishedComment(invocation.getArgument(0), invocation.getArgument(1),
                            invocation.getArgument(3));
                });

        CommentPublication publication = publisher.publish(task, report, "## Review Summary");

        ArgumentCaptor<LineComment> commentCaptor = ArgumentCaptor.forClass(LineComment.class);
        verify(scmClient, times(4)).publishLineComment(
                eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), commentCaptor.capture(), anyString());

        LineComment fallback = commentCaptor.getAllValues().get(1);
        assertEquals("UserService.java", fallback.filePath());
        assertEquals(PositionType.FILE, fallback.positionType());
        assertEquals(0, fallback.oldLine());
        assertEquals(0, fallback.newLine());

        assertEquals(3, publication.lineComments().size());
        PublishedComment recorded = publicationStore.findPublished(REPOSITORY_ID, MERGE_REQUEST_ID, SHA)
                .stream().filter(c -> c.findingKey().startsWith("security:"))
                .findFirst().orElseThrow();
        assertEquals("file", recorded.kind());
    }

    @Test
    void distinctCategoriesAtTheSamePositionAreBothPublishedAndRecorded() {
        stubSuccessfulLinePublishing();
        AggregatedReport sameLineReport = new AggregatedReport("group/project#42", "2 issues.", 1, 1, 0,
                List.of(
                        new ReviewResult("security", ReviewSeverity.CRITICAL, "SQL_INJECTION",
                                "UserService.java", PositionType.NEW, 0, 0, 42, 45,
                                "SQL Injection risk", "User input not sanitized", "Use prepared statements"),
                        new ReviewResult("security", ReviewSeverity.MAJOR, "XSS",
                                "UserService.java", PositionType.NEW, 0, 0, 42, 45,
                                "XSS risk", "Unescaped output", "Escape output")));

        CommentPublication publication = publisher.publish(task, sameLineReport, "## Review Summary");

        assertEquals(2, publication.lineComments().size(),
                "both distinct findings must be surfaced even at the same position");
        assertEquals(2, publicationStore.findPublished(REPOSITORY_ID, MERGE_REQUEST_ID, SHA).size(),
                "the category must keep the two findings distinct in the publication store");
        ArgumentCaptor<String> markerCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmClient, times(2)).publishLineComment(
                eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), any(LineComment.class), markerCaptor.capture());
        assertEquals(2, markerCaptor.getAllValues().stream().distinct().count());
    }

    @Test
    void distinctEndLinesAtTheSameStartAreBothPublishedAndRecorded() {
        stubSuccessfulLinePublishing();
        AggregatedReport sameStartReport = new AggregatedReport("group/project#42", "2 issues.", 0, 0, 2,
                List.of(
                        new ReviewResult("logic", ReviewSeverity.MINOR, "NULL_CHECK",
                                "Config.java", PositionType.NEW, 0, 0, 42, 45,
                                "Null check range A", "Input may be null", null),
                        new ReviewResult("logic", ReviewSeverity.MINOR, "NULL_CHECK",
                                "Config.java", PositionType.NEW, 0, 0, 42, 50,
                                "Null check range B", "Input may be null", null)));

        CommentPublication publication = publisher.publish(task, sameStartReport, "## Review Summary");

        assertEquals(2, publication.lineComments().size(),
                "findings that differ only by end line must both be surfaced");
        assertEquals(2, publicationStore.findPublished(REPOSITORY_ID, MERGE_REQUEST_ID, SHA).size(),
                "the end line must keep the two findings distinct in the publication store");
        ArgumentCaptor<String> markerCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmClient, times(2)).publishLineComment(
                eq(REPOSITORY_ID), eq(MERGE_REQUEST_ID), any(LineComment.class), markerCaptor.capture());
        assertEquals(2, markerCaptor.getAllValues().stream().distinct().count());
    }

    @Test
    void failedFindingIsNeverDroppedSilently() {
        when(scmClient.publishLineComment(anyString(), anyInt(), any(LineComment.class), anyString()))
                .thenThrow(new IllegalStateException("GitLab API POST failed: HTTP 500"));

        assertThrows(IllegalStateException.class,
                () -> publisher.publish(task, report, "## Review Summary"));
        assertTrue(publicationStore.findPublished(REPOSITORY_ID, MERGE_REQUEST_ID, SHA).isEmpty());
    }

    private void seedAllFindingsAsPublished(String sha) {
        publicationStore.markPublished(published(sha, "security:UserService.java:NEW:42:SQL_INJECTION:45", "line", "d1", "n1"));
        publicationStore.markPublished(published(sha, "logic:Config.java:OLD:10:NULL_CHECK:10", "line", "d2", "n2"));
        publicationStore.markPublished(published(sha, "code-style:App.java:FILE:0:NAMING:0", "file", null, "n3"));
    }

    private void stubSuccessfulLinePublishing() {
        when(scmClient.publishLineComment(anyString(), anyInt(), any(LineComment.class), anyString()))
                .thenAnswer(invocation -> publishedComment(invocation.getArgument(0),
                        invocation.getArgument(1), invocation.getArgument(3)));
    }

    private PublishedComment publishedComment(String repositoryId, int mergeRequestId, String marker) {
        return new PublishedComment(repositoryId, mergeRequestId, SHA, marker, "line",
                "discussion-" + marker, "note-" + marker);
    }

    private static PublishedComment published(String sha, String findingKey, String kind,
                                              String discussionId, String noteId) {
        return new PublishedComment(REPOSITORY_ID, MERGE_REQUEST_ID, sha, findingKey, kind,
                discussionId, noteId);
    }

    private static ReviewTask task(String sourceSha) {
        return new ReviewTask(
                "gitlab", REPOSITORY_ID, "group/project", MERGE_REQUEST_ID,
                "Test MR", "desc", "feature/x", "main",
                sourceSha, "target-sha", TriggerEvent.GITLAB_MR_OPEN);
    }

    private static AggregatedReport report() {
        List<ReviewResult> results = List.of(
                new ReviewResult("security", ReviewSeverity.CRITICAL, "SQL_INJECTION",
                        "UserService.java", PositionType.NEW, 0, 0, 42, 45,
                        "SQL Injection risk", "User input not sanitized",
                        "Use prepared statements"),
                new ReviewResult("logic", ReviewSeverity.MAJOR, "NULL_CHECK",
                        "Config.java", PositionType.OLD, 10, 10, 0, 0,
                        "Missing null check", "Input may be null", null),
                new ReviewResult("code-style", ReviewSeverity.MINOR, "NAMING",
                        "App.java", PositionType.NEW, 0, 0, 0, 0,
                        "Poor variable name", "Variable 'x'", null));
        return new AggregatedReport("group/project#42", "Found 3 issues.", 1, 1, 1, results);
    }

    /** In-memory {@link CommentPublicationStore} keyed like the JDBC adapter. */
    private static final class InMemoryCommentPublicationStore implements CommentPublicationStore {

        private final Map<String, PublishedComment> published = new LinkedHashMap<>();

        @Override
        public List<PublishedComment> findPublished(String repositoryId, int mergeRequestId, String sourceSha) {
            return published.values().stream()
                    .filter(c -> c.repositoryId().equals(repositoryId)
                            && c.mergeRequestId() == mergeRequestId
                            && c.sourceSha().equals(sourceSha))
                    .toList();
        }

        @Override
        public void markPublished(PublishedComment comment) {
            // The table upserts defensively; a duplicate key within one publish run is a
            // publisher bug (distinct findings must have distinct keys), so fail loudly.
            String key = String.join("|", comment.repositoryId(),
                    String.valueOf(comment.mergeRequestId()), comment.sourceSha(), comment.findingKey());
            if (published.containsKey(key)) {
                throw new IllegalStateException("duplicate finding key: " + key);
            }
            published.put(key, comment);
        }
    }
}
