package com.ai.code.review.contract;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Compile-level contract test: exercises every new provider-neutral contract type.
 * Guards the T1 boundary so later tasks (ArchUnit, GitLab SCM, F-04/F-07) have
 * a stable, Spring-free, SDK-free contract surface.
 */
class ContractTest {

    @Test
    void reviewTaskAndChangedFileKeepCompatibilityShape() {
        ReviewTask task = new ReviewTask(
                "gitlab", "123", "group/project", 42,
                "Title", "Description", "feature/x", "main",
                "source-sha", "target-sha",
                TriggerEvent.GITLAB_MR_OPEN
        );
        assertEquals("group/project#42", task.prId());
        assertEquals("group/project", task.repositoryPath());
        assertEquals(42, task.mergeRequestId());

        // Temporary 5-arg compatibility constructor + filePath() accessor (removed in Task 5).
        ChangedFile compat = new ChangedFile(
                "src/main/java/A.java", ChangeType.MODIFIED, 3, 1, "diff content");
        assertEquals("src/main/java/A.java", compat.filePath());
        assertEquals(ChangeType.MODIFIED, compat.changeType());
        assertEquals(3, compat.additions());
        assertEquals(1, compat.deletions());
        assertEquals("diff content", compat.diffContent());

        // Canonical 9-arg shape.
        ChangedFile full = new ChangedFile(
                "old/A.java", "new/A.java", ChangeType.RENAMED, 0, 0, "diff", "old", "new", false);
        assertEquals("new/A.java", full.filePath());
        assertEquals("old/A.java", full.oldPath());
        assertEquals("new/A.java", full.newPath());
        assertFalse(full.truncated());
    }

    @Test
    void reviewResultSupportsCanonicalAndCompatibilityConstructors() {
        // 9-arg compatibility constructor maps to PositionType.NEW.
        ReviewResult compat = new ReviewResult(
                "agent", ReviewSeverity.MAJOR, "category", "File.java",
                10, 12, "Title", "Description", "Suggestion");
        assertEquals("agent", compat.agentId());
        assertEquals(PositionType.NEW, compat.positionType());
        assertEquals(0, compat.oldLineStart());
        assertEquals(10, compat.newLineStart());
        assertEquals(10, compat.lineStart());
        assertEquals(12, compat.lineEnd());

        // Canonical 13-arg shape; lineStart()/lineEnd() prefer the new-line range.
        ReviewResult canonical = new ReviewResult(
                "agent", ReviewSeverity.MAJOR, "category", "File.java",
                PositionType.OLD, 5, 7, 0, 0,
                "Title", "Description", "Suggestion");
        assertEquals(PositionType.OLD, canonical.positionType());
        assertEquals(5, canonical.lineStart());
        assertEquals(7, canonical.lineEnd());
    }

    @Test
    void newContractRecordsAreConstructable() {
        MergeRequestMetadata metadata = new MergeRequestMetadata(
                "gitlab", "123", "group/project", 42, "Title", "Description",
                "feature/x", "main", "source-sha", "target-sha");
        assertEquals(42, metadata.mergeRequestId());

        LineComment lineComment = new LineComment("File.java", PositionType.NEW, 0, 10, "body");
        assertEquals(PositionType.NEW, lineComment.positionType());

        PublishedComment published = new PublishedComment(
                "123", 42, "source-sha", "key", "line", "discussion", "note");
        CommentPublication publication = new CommentPublication(1L, List.of(published));
        assertEquals(1L, publication.summaryCommentId());
        assertEquals(1, publication.lineComments().size());

        ToolFinding finding = new ToolFinding(
                "spotbugs", "rule", ReviewSeverity.MAJOR, "SECURITY", "File.java", 1, 2, "message");
        ToolExecutionResult toolResult = new ToolExecutionResult(
                ToolExecutionStatus.SUCCESS, List.of(finding), List.of(), Duration.ofSeconds(1));
        StaticAnalysisReport staticAnalysis = new StaticAnalysisReport(
                ToolExecutionStatus.SUCCESS, List.of(finding), List.of(), Duration.ofSeconds(1));
        assertEquals(ToolExecutionStatus.SUCCESS, toolResult.status());
        assertEquals(ToolExecutionStatus.SUCCESS, staticAnalysis.status());

        SourceWorkspace workspace = new SourceWorkspace(
                Path.of("/tmp/ws"), "source-sha", "target-sha",
                BuildSystem.MAVEN, List.of("File.java"));
        assertEquals(BuildSystem.MAVEN, workspace.buildSystem());

        DependencyEdge edge = new DependencyEdge("A.java", "B.java", DependencyEdgeType.IMPORT);
        DependencyGraph graph = new DependencyGraph(Set.of("A.java", "B.java"), Set.of(edge));
        assertEquals(2, graph.nodes().size());
        assertEquals(1, graph.edges().size());

        ContextWindow window = new ContextWindow("File.java", 1, 5, List.of("a", "b"), false);
        RelatedFile related = new RelatedFile("B.java", DependencyEdgeType.IMPORT, "content", false);
        assertEquals("B.java", related.filePath());
        assertFalse(window.truncated());

        DiffLine diffLine = new DiffLine(LineType.ADDED, 0, 10, "+line");
        assertEquals(LineType.ADDED, diffLine.type());

        CodeContext context = new CodeContext(
                "group/project#42",
                List.of(new ChangedFile("File.java", ChangeType.MODIFIED, 1, 0, "diff")),
                List.of(),
                List.of(),
                List.of(),
                graph,
                workspace,
                false,
                List.of());
        ReviewInput input = new ReviewInput(context, staticAnalysis);
        assertNotNull(input.context());
        assertNotNull(input.staticAnalysis());

        // Kept/moved shared records.
        DiffBlock diffBlock = new DiffBlock("File.java", 1, 1, 1, 1, "@@ -1,1 +1,1 @@", List.of(new DiffLine(LineType.CONTEXT, 1, 1, " x")));
        assertEquals("File.java", diffBlock.filePath());
        ReviewResultList resultList = new ReviewResultList(List.of(sampleResult()));
        assertEquals(1, resultList.results().size());
        AggregatedReport report = new AggregatedReport("pr", "summary", 0, 1, 2, List.of());
        assertEquals("pr", report.prId());
    }

    @Test
    void portsAreDeclaredAsPlainInterfaces() {
        assertTrue(ScmClient.class.isInterface());
        assertTrue(StaticAnalysisTool.class.isInterface());
        assertTrue(CommentPublisher.class.isInterface());
        assertTrue(ReviewEventStore.class.isInterface());
        assertTrue(CommentPublicationStore.class.isInterface());
        assertTrue(ReviewAgent.class.isInterface());
        assertEquals(ReviewEventState.IN_PROGRESS, ReviewEventState.valueOf("IN_PROGRESS"));
    }

    private static ReviewResult sampleResult() {
        return new ReviewResult("agent", ReviewSeverity.INFO, "cat", "File.java", 1, 1, "t", "d", "s");
    }
}
