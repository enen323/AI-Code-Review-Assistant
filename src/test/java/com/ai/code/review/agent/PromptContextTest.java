package com.ai.code.review.agent;

import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.CodeContext;
import com.ai.code.review.contract.ContextWindow;
import com.ai.code.review.contract.DependencyEdgeType;
import com.ai.code.review.contract.RelatedFile;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link PromptContext}: the F-04 context must reach the prompt with
 * file paths and line numbers, bounded by {@code review.agent.max-context-chars}.
 */
class PromptContextTest {

    private static final int MAX_CHARS = 500;

    @Test
    void surroundingCodeRendersFilePathAndLineNumbers() {
        CodeContext context = context(
                List.of(new ContextWindow("src/main/java/A.java", 41, 43,
                        List.of("class A {", "    void run() {}", "}"), false)),
                List.of());

        String section = new PromptContext(MAX_CHARS).surroundingCode(context);

        assertTrue(section.contains("### src/main/java/A.java:41-43"), section);
        assertTrue(section.contains("41: class A {"), section);
        assertTrue(section.contains("42:     void run() {}"), section);
        assertTrue(section.contains("43: }"), section);
    }

    @Test
    void zeroValuedWindowStillRendersLines() {
        // ContextWindowBuilder uses 0 when the window is not line-anchored.
        CodeContext context = context(
                List.of(new ContextWindow("A.java", 0, 0, List.of("first", "second"), false)),
                List.of());

        String section = new PromptContext(MAX_CHARS).surroundingCode(context);

        assertTrue(section.contains("0: first"), section);
        assertTrue(section.contains("1: second"), section);
    }

    @Test
    void relatedFilesRenderPathAndContent() {
        CodeContext context = context(List.of(),
                List.of(new RelatedFile("src/main/java/B.java", DependencyEdgeType.IMPORT,
                        "class B { int x; }", false)));

        String section = new PromptContext(MAX_CHARS).relatedFiles(context);

        assertTrue(section.contains("## Related files"), section);
        assertTrue(section.contains("### src/main/java/B.java (IMPORT)"), section);
        assertTrue(section.contains("class B { int x; }"), section);
        assertFalse(section.contains("RelatedFile["), "raw record toString must never be rendered");
    }

    @Test
    void hugeSurroundingCodeIsCappedAndMarkedTruncated() {
        List<ContextWindow> windows = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            windows.add(new ContextWindow("File" + i + ".java", 1, 100, lines(100, 100), false));
        }

        String section = new PromptContext(MAX_CHARS).surroundingCode(context(windows, List.of()));

        assertTrue(section.length() <= MAX_CHARS, "section length " + section.length());
        assertTrue(section.contains("truncated"), section);
    }

    @Test
    void hugeRelatedFilesAreCappedAndMarkedTruncated() {
        List<RelatedFile> files = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            files.add(new RelatedFile("File" + i + ".java", DependencyEdgeType.IMPORT,
                    String.join("\n", lines(100, 100)), false));
        }

        String section = new PromptContext(MAX_CHARS).relatedFiles(context(List.of(), files));

        assertTrue(section.length() <= MAX_CHARS, "section length " + section.length());
        assertTrue(section.contains("truncated"), section);
    }

    @Test
    void absentContextRendersEmptySections() {
        PromptContext promptContext = new PromptContext(MAX_CHARS);

        assertEquals("", promptContext.surroundingCode(null));
        assertEquals("", promptContext.relatedFiles(null));
        assertEquals("", promptContext.surroundingCode(context(List.of(), List.of())));
        assertEquals("", promptContext.relatedFiles(context(List.of(), List.of())));
    }

    private static CodeContext context(List<ContextWindow> windows, List<RelatedFile> relatedFiles) {
        ChangedFile file = new ChangedFile("A.java", "A.java", ChangeType.MODIFIED,
                1, 0, "diff", null, "class A {}", false);
        return new CodeContext("group/project#1", List.of(file), List.of(),
                windows, relatedFiles, null, null, false, List.of());
    }

    private static List<String> lines(int count, int length) {
        String line = "x".repeat(length);
        return IntStream.range(0, count).mapToObj(i -> line).collect(Collectors.toList());
    }
}
