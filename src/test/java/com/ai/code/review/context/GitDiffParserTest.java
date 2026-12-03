package com.ai.code.review.context;

import com.ai.code.review.contract.DiffBlock;
import com.ai.code.review.contract.DiffLine;
import com.ai.code.review.contract.LineType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for GitDiffParser with real unified diff format, including the
 * DiffLine migration (old/new line numbers and change type).
 */
class GitDiffParserTest {

    private GitDiffParser parser;

    @BeforeEach
    void setUp() {
        parser = new GitDiffParser();
    }

    @Test
    void testParseSimpleAdditionDiff() {
        String diff = """
                @@ -1,3 +1,6 @@
                 line1
                +new line
                +another new line
                 line2
                 line3
                """;

        List<DiffBlock> blocks = parser.parseDiff("Test.java", diff);

        assertEquals(1, blocks.size());
        DiffBlock block = blocks.get(0);
        assertEquals("Test.java", block.filePath());
        assertEquals(1, block.oldStartLine());
        assertEquals(1, block.newStartLine());
        assertEquals(3, block.oldLines());
        assertEquals(6, block.newLines());

        assertEquals(5, block.lines().size());
        assertEquals(" line1", block.lines().get(0).content());
        assertEquals("+new line", block.lines().get(1).content());
        assertEquals("+another new line", block.lines().get(2).content());
        assertEquals(" line2", block.lines().get(3).content());
        assertEquals(" line3", block.lines().get(4).content());
    }

    @Test
    void testParseDeletionDiff() {
        String diff = """
                @@ -10,7 +10,5 @@
                 context
                -deleted line 1
                -deleted line 2
                 keep
                 still here
                -removed
                 end
                """;

        List<DiffBlock> blocks = parser.parseDiff("Test.java", diff);

        assertEquals(1, blocks.size());
        DiffBlock block = blocks.get(0);
        assertEquals(10, block.oldStartLine());
        assertEquals(10, block.newStartLine());
        assertEquals(7, block.oldLines());
        assertEquals(5, block.newLines());
        assertEquals(7, block.lines().size());
    }

    @Test
    void testParseMultipleHunks() {
        String diff = """
                @@ -1,4 +1,5 @@
                 first
                +inserted
                 second
                 third
                 fourth
                @@ -20,3 +21,6 @@
                 old code
                +new code block
                +more new code
                +even more
                 unchanged
                """;

        List<DiffBlock> blocks = parser.parseDiff("MultiHunk.java", diff);

        assertEquals(2, blocks.size());

        DiffBlock hunk1 = blocks.get(0);
        assertEquals(1, hunk1.oldStartLine());
        assertEquals(1, hunk1.newStartLine());
        assertEquals(4, hunk1.oldLines());
        assertEquals(5, hunk1.newLines());
        assertEquals("@@ -1,4 +1,5 @@", hunk1.header());

        DiffBlock hunk2 = blocks.get(1);
        assertEquals(20, hunk2.oldStartLine());
        assertEquals(21, hunk2.newStartLine());
        assertEquals(3, hunk2.oldLines());
        assertEquals(6, hunk2.newLines());
        assertEquals("@@ -20,3 +21,6 @@", hunk2.header());
    }

    @Test
    void testParseSingleLineHunk() {
        String diff = """
                @@ -1 +1,2 @@
                 single line
                +added line
                """;

        List<DiffBlock> blocks = parser.parseDiff("Single.java", diff);

        assertEquals(1, blocks.size());
        DiffBlock block = blocks.get(0);
        assertEquals(1, block.oldStartLine());
        assertEquals(1, block.newStartLine());
        assertEquals(1, block.oldLines());
        assertEquals(2, block.newLines());
    }

    @Test
    void testParseNewFileDiff() {
        String diff = """
                @@ -0,0 +1,4 @@
                +new file line 1
                +new file line 2
                +new file line 3
                +new file line 4
                """;

        List<DiffBlock> blocks = parser.parseDiff("NewFile.java", diff);

        assertEquals(1, blocks.size());
        DiffBlock block = blocks.get(0);
        assertEquals(0, block.oldStartLine());
        assertEquals(1, block.newStartLine());
        assertEquals(0, block.oldLines());
        assertEquals(4, block.newLines());
        assertEquals(4, block.lines().size());
    }

    @Test
    void testParseEmptyDiff() {
        List<DiffBlock> blocks = parser.parseDiff("Empty.java", "");
        assertTrue(blocks.isEmpty());

        blocks = parser.parseDiff("Empty.java", null);
        assertTrue(blocks.isEmpty());
    }

    @Test
    void testParseRealWorldDiff() {
        String diff = """
                diff --git a/src/main/java/com/example/Service.java b/src/main/java/com/example/Service.java
                index 1234567..abcdef0 100644
                --- a/src/main/java/com/example/Service.java
                +++ b/src/main/java/com/example/Service.java
                @@ -15,6 +15,8 @@ public class Service {
                     private final Repository repository;

                     public Result process(Input input) {
                +        log.debug("Processing input: {}", input);
                +
                         ValidationResult validation = validate(input);
                         if (!validation.isValid()) {
                             return Result.invalid(validation);
                @@ -45,8 +47,9 @@ public class Service {
                     private ValidationResult validate(Input input) {
                         if (input == null) {
                -            throw new IllegalArgumentException("Input must not be null");
                +            log.warn("Null input received");
                +            return ValidationResult.invalid("Input must not be null");
                         }
                -        return ValidationResult.valid();
                +        return ValidationResult.valid(input.sanitize());
                     }
                 }
                """;

        List<DiffBlock> blocks = parser.parseDiff("src/main/java/com/example/Service.java", diff);

        assertEquals(2, blocks.size());

        DiffBlock hunk1 = blocks.get(0);
        assertEquals(15, hunk1.oldStartLine());
        assertEquals(15, hunk1.newStartLine());
        assertEquals(6, hunk1.oldLines());
        assertEquals(8, hunk1.newLines());

        DiffBlock hunk2 = blocks.get(1);
        assertEquals(45, hunk2.oldStartLine());
        assertEquals(47, hunk2.newStartLine());
        assertEquals(8, hunk2.oldLines());
        assertEquals(9, hunk2.newLines());
    }

    @Test
    void contextLinesCarryBothLineNumbers() {
        String diff = """
                @@ -1,3 +1,6 @@
                 line1
                +new line
                +another new line
                 line2
                 line3
                """;

        List<DiffBlock> blocks = parser.parseDiff("Test.java", diff);
        List<DiffLine> lines = blocks.get(0).lines();

        assertEquals(LineType.CONTEXT, lines.get(0).type());
        assertEquals(1, lines.get(0).oldLineNumber());
        assertEquals(1, lines.get(0).newLineNumber());

        assertEquals(LineType.ADDED, lines.get(1).type());
        assertEquals(0, lines.get(1).oldLineNumber());
        assertEquals(2, lines.get(1).newLineNumber());

        assertEquals(LineType.CONTEXT, lines.get(3).type());
        assertEquals(2, lines.get(3).oldLineNumber());
        assertEquals(4, lines.get(3).newLineNumber());
    }

    @Test
    void deletedFilePreservesDeletedLinesWithOldNumbers() {
        String diff = """
                @@ -1,3 +0,0 @@
                -line one
                -line two
                -line three
                """;

        List<DiffBlock> blocks = parser.parseDiff("Gone.java", diff);
        List<DiffLine> lines = blocks.get(0).lines();

        assertEquals(3, lines.size());
        assertEquals(LineType.DELETED, lines.get(0).type());
        assertEquals(1, lines.get(0).oldLineNumber());
        assertEquals(0, lines.get(0).newLineNumber());
        assertEquals("-line one", lines.get(0).content());

        assertEquals(LineType.DELETED, lines.get(2).type());
        assertEquals(3, lines.get(2).oldLineNumber());
        assertEquals(0, lines.get(2).newLineNumber());
    }

    @Test
    void addedFileCarriesAddedLinesWithNewNumbers() {
        String diff = """
                @@ -0,0 +1,3 @@
                +first
                +second
                +third
                """;

        List<DiffBlock> blocks = parser.parseDiff("New.java", diff);
        List<DiffLine> lines = blocks.get(0).lines();

        assertEquals(3, lines.size());
        assertEquals(LineType.ADDED, lines.get(0).type());
        assertEquals(0, lines.get(0).oldLineNumber());
        assertEquals(1, lines.get(0).newLineNumber());

        assertEquals(LineType.ADDED, lines.get(2).type());
        assertEquals(0, lines.get(2).oldLineNumber());
        assertEquals(3, lines.get(2).newLineNumber());
    }
}
