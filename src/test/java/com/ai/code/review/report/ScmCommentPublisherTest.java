package com.ai.code.review.report;

import com.ai.code.review.contract.AggregatedReport;
import com.ai.code.review.contract.CommentPublication;
import com.ai.code.review.contract.LineComment;
import com.ai.code.review.contract.PositionType;
import com.ai.code.review.contract.ReviewResult;
import com.ai.code.review.contract.ReviewSeverity;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ScmClient;
import com.ai.code.review.contract.TriggerEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link ScmCommentPublisher} publishing through the
 * provider-neutral {@link ScmClient} port.
 */
class ScmCommentPublisherTest {

    private ScmClient scmClient;
    private ScmCommentPublisher publisher;

    private ReviewTask task;
    private AggregatedReport report;

    @BeforeEach
    void setUp() {
        scmClient = mock(ScmClient.class);
        ReportGenerator reportGenerator = mock(ReportGenerator.class);
        publisher = new ScmCommentPublisher(scmClient, reportGenerator);

        task = new ReviewTask(
                "gitlab", "123", "group/project", 42,
                "Test MR", "desc", "feature/x", "main",
                "source-sha", "target-sha", TriggerEvent.GITLAB_MR_OPEN);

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

        report = new AggregatedReport(
                "group/project#42",
                "Found 1 critical, 1 major, 1 minor issues across 3 files.",
                1, 1, 1,
                results);
    }

    @Test
    void publishesSummaryExactlyOnceWithMarker() {
        when(scmClient.publishSummaryComment(anyString(), anyInt(), anyString(), any(), anyString()))
                .thenReturn(100L);

        publisher.publish(task, report, "## Review Summary");

        ArgumentCaptor<String> bodyCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> markerCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmClient, times(1)).publishSummaryComment(
                org.mockito.ArgumentMatchers.eq("123"),
                org.mockito.ArgumentMatchers.eq(42),
                bodyCaptor.capture(),
                any(),
                markerCaptor.capture());

        assertEquals("ai-code-review:group/project#42:source-sha", markerCaptor.getValue());
        assertTrue(bodyCaptor.getValue().contains("## Review Summary"),
                "summary body should contain the provided markdown");
        assertTrue(bodyCaptor.getValue().contains(markerCaptor.getValue()),
                "summary body should embed the marker for later lookup");
    }

    @Test
    void publishesLineCommentPerFindingWithExpectedPosition() {
        publisher.publish(task, report, "## Review Summary");

        ArgumentCaptor<LineComment> commentCaptor = ArgumentCaptor.forClass(LineComment.class);
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmClient, times(3)).publishLineComment(
                org.mockito.ArgumentMatchers.eq("123"),
                org.mockito.ArgumentMatchers.eq(42),
                commentCaptor.capture(),
                keyCaptor.capture());

        List<LineComment> comments = commentCaptor.getAllValues();
        List<String> keys = keyCaptor.getAllValues();

        assertEquals(3, comments.size());

        LineComment newLine = comments.get(0);
        assertEquals("UserService.java", newLine.filePath());
        assertEquals(PositionType.NEW, newLine.positionType());
        assertEquals(42, newLine.newLine());
        assertEquals(0, newLine.oldLine());
        assertEquals("security:UserService.java:NEW:42", keys.get(0));

        LineComment oldLine = comments.get(1);
        assertEquals("Config.java", oldLine.filePath());
        assertEquals(PositionType.OLD, oldLine.positionType());
        assertEquals(10, oldLine.oldLine());
        assertEquals(0, oldLine.newLine());
        assertEquals("logic:Config.java:OLD:10", keys.get(1));
    }

    @Test
    void findingWithoutUsableLineIsPublishedAsFile() {
        publisher.publish(task, report, "## Review Summary");

        ArgumentCaptor<LineComment> commentCaptor = ArgumentCaptor.forClass(LineComment.class);
        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(scmClient, times(3)).publishLineComment(
                org.mockito.ArgumentMatchers.eq("123"),
                org.mockito.ArgumentMatchers.eq(42),
                commentCaptor.capture(),
                keyCaptor.capture());

        LineComment fileComment = commentCaptor.getAllValues().get(2);
        assertEquals("App.java", fileComment.filePath());
        assertEquals(PositionType.FILE, fileComment.positionType());
        assertEquals(0, fileComment.oldLine());
        assertEquals(0, fileComment.newLine());
        assertEquals("code-style:App.java:FILE:0", keyCaptor.getAllValues().get(2));
    }

    @Test
    void returnedPublicationCarriesSummaryIdAndEmptyLineComments() {
        when(scmClient.publishSummaryComment(anyString(), anyInt(), anyString(), any(), anyString()))
                .thenReturn(100L);

        CommentPublication publication = publisher.publish(task, report, "## Review Summary");

        assertEquals(100L, publication.summaryCommentId());
        assertTrue(publication.lineComments().isEmpty(),
                "publishLineComment returns void, so line comments are not yet surfaced");
    }
}
