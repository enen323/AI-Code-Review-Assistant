package com.ai.code.review.context;

import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.ContextWindow;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link ContextWindowBuilder}: hunk windows in the file's own line
 * space, deleted-file old lines, renamed-file new lines, and truncation markers.
 */
class ContextWindowBuilderTest {

    private static final String FIVE_LINES = """
            line1
            line2
            line3
            line4
            line5
            """;

    private final ContextWindowBuilder builder =
            new ContextWindowBuilder(new GitDiffParser(), ReviewLimits.defaults());

    @Test
    void clampsWindowToFileBoundsAndMarksTruncated() {
        ChangedFile file = new ChangedFile(
                "a/Service.java", "a/Service.java", ChangeType.MODIFIED, 0, 0,
                "@@ -2,2 +2,2 @@\n line2\n line3\n", null, FIVE_LINES, false);

        List<ContextWindow> windows = builder.buildWindows(file, 10, 10);

        assertEquals(1, windows.size());
        ContextWindow window = windows.get(0);
        assertEquals("a/Service.java", window.filePath());
        assertEquals(1, window.startLine());
        assertEquals(5, window.endLine());
        assertEquals(List.of("line1", "line2", "line3", "line4", "line5"), window.lines());
        assertTrue(window.truncated(), "window clamped to file bounds must be marked truncated");
    }

    @Test
    void deletedFileUsesOldLinesAndOldPath() {
        ChangedFile file = new ChangedFile(
                "a/Old.java", "/dev/null", ChangeType.DELETED, 0, 0,
                "@@ -1,3 +0,0 @@\n-line1\n-line2\n-line3\n", FIVE_LINES, null, false);

        List<ContextWindow> windows = builder.buildWindows(file, 1, 1);

        assertEquals(1, windows.size());
        ContextWindow window = windows.get(0);
        assertEquals("a/Old.java", window.filePath());
        assertEquals(1, window.startLine());
        assertEquals(4, window.endLine());
        assertEquals("line1", window.lines().get(0));
        assertTrue(window.truncated(), "old-line window clamped to file bounds must be marked");
    }

    @Test
    void renamedFileUsesNewLinesAndNewPath() {
        ChangedFile file = new ChangedFile(
                "a/Old.java", "a/New.java", ChangeType.RENAMED, 0, 0,
                "@@ -1,2 +1,2 @@\n line1\n line2\n", null, FIVE_LINES, false);

        List<ContextWindow> windows = builder.buildWindows(file, 1, 1);

        assertEquals(1, windows.size());
        ContextWindow window = windows.get(0);
        assertEquals("a/New.java", window.filePath());
        assertEquals(1, window.startLine());
        assertEquals(3, window.endLine());
        assertEquals("line1", window.lines().get(0));
    }

    @Test
    void marksOversizedFileTruncated() {
        ReviewLimits tiny = new ReviewLimits(
                1024, 100, 10, 10, 10, 20, 500, 2000, Duration.ofMinutes(10), 4);
        ContextWindowBuilder tinyBuilder = new ContextWindowBuilder(new GitDiffParser(), tiny);

        ChangedFile file = new ChangedFile(
                "a/Big.java", "a/Big.java", ChangeType.MODIFIED, 0, 0,
                "@@ -1,1 +1,1 @@\n abcdefghijklmnop\n", null, "abcdefghijklmnopqrstuvwxyz", false);

        List<ContextWindow> windows = tinyBuilder.buildWindows(file, 0, 0);

        assertEquals(1, windows.size());
        assertTrue(windows.get(0).truncated(), "oversized file must be marked truncated");
        assertEquals(List.of("abcdefghijklmnopqrstuvwxyz"), windows.get(0).lines());
    }

    @Test
    void pureDeletionHunkInModifiedFileAnchorsNewLineSpace() {
        String content = "l1\nl2\nl3\nl4\nl5\nl6\nl7\nl8\nl9\nl10\n";
        ChangedFile file = new ChangedFile(
                "a/Service.java", "a/Service.java", ChangeType.MODIFIED, 0, 0,
                "@@ -10,3 +7,0 @@\n-line a\n-line b\n-line c\n", null, content, false);

        List<ContextWindow> windows = builder.buildWindows(file, 1, 1);

        assertEquals(1, windows.size());
        ContextWindow window = windows.get(0);
        // Zero-width deletion anchors at new line 7, not old line 10.
        assertEquals(6, window.startLine());
        assertEquals(8, window.endLine());
        assertEquals(List.of("l6", "l7", "l8"), window.lines());
        assertFalse(window.truncated());
    }

    @Test
    void returnsEmptyWhenContentMissing() {
        ChangedFile file = new ChangedFile(
                "a/Empty.java", "a/Empty.java", ChangeType.MODIFIED, 0, 0,
                "@@ -1,1 +1,1 @@\n x\n", null, null, false);

        assertTrue(builder.buildWindows(file, 10, 10).isEmpty());
    }
}
