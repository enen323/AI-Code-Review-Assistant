package com.ai.code.review.agent;

import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.PositionType;
import com.ai.code.review.contract.ReviewResult;
import com.ai.code.review.contract.ReviewSeverity;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Path and line validation is the single trust boundary for LLM findings.
 * A finding is either normalized against the real changed files or rejected
 * with a specific reason; it is never accepted on a blank or hallucinated path.
 */
class ReviewResultValidatorTest {

    private static final String SERVICE_PATH = "src/main/java/com/example/Service.java";
    private static final String DELETED_PATH = "src/main/java/com/example/Deleted.java";

    private final ReviewResultValidator validator = new ReviewResultValidator();

    @Test
    void rejectsMissingSeverity() {
        ReviewResult noSeverity = new ReviewResult("agent", null, "cat", SERVICE_PATH,
                PositionType.NEW, 0, 0, 1, 1, "t", "d", "s");

        ValidationResult result = validator.validate(noSeverity, changedFiles());

        assertNull(result.normalized());
        assertTrue(result.rejectionReason().toLowerCase().contains("severity"),
                result.rejectionReason());
    }

    @Test
    void rejectsBlankPath() {
        ValidationResult result = validator.validate(
                finding("", PositionType.NEW, 0, 0, 1, 1), changedFiles());

        assertNull(result.normalized());
        assertTrue(result.rejectionReason().toLowerCase().contains("blank"));
    }

    @Test
    void rejectsPosixAbsolutePath() {
        ValidationResult result = validator.validate(
                finding("/etc/passwd", PositionType.NEW, 0, 0, 1, 1), changedFiles());

        assertNull(result.normalized());
        assertTrue(result.rejectionReason().toLowerCase().contains("absolute"));
    }

    @Test
    void rejectsWindowsDrivePath() {
        ValidationResult result = validator.validate(
                finding("C:\\repo\\Service.java", PositionType.NEW, 0, 0, 1, 1), changedFiles());

        assertNull(result.normalized());
        assertTrue(result.rejectionReason().toLowerCase().contains("absolute"));
    }

    @Test
    void rejectsUncPath() {
        ValidationResult result = validator.validate(
                finding("\\\\server\\share\\Service.java", PositionType.NEW, 0, 0, 1, 1), changedFiles());

        assertNull(result.normalized());
        assertTrue(result.rejectionReason().toLowerCase().contains("unc"));
    }

    @Test
    void rejectsParentTraversal() {
        ValidationResult result = validator.validate(
                finding("src/main/java/../../etc/passwd", PositionType.NEW, 0, 0, 1, 1), changedFiles());

        assertNull(result.normalized());
        assertTrue(result.rejectionReason().contains(".."));
    }

    @Test
    void rejectsHallucinatedPath() {
        ValidationResult result = validator.validate(
                finding("src/main/java/com/example/Missing.java", PositionType.NEW, 0, 0, 1, 1),
                changedFiles());

        assertNull(result.normalized());
        assertTrue(result.rejectionReason().toLowerCase().contains("hallucinated"));
    }

    @Test
    void normalizesBackslashesAndMatchesChangedFile() {
        ValidationResult result = validator.validate(
                finding("src\\main\\java\\com\\example\\Service.java", PositionType.NEW, 0, 0, 1, 2),
                changedFiles());

        assertNull(result.rejectionReason());
        assertEquals(SERVICE_PATH, result.normalized().filePath());
    }

    @Test
    void stripsLeadingDotSlash() {
        ValidationResult result = validator.validate(
                finding("./src/main/java/com/example/Service.java", PositionType.NEW, 0, 0, 1, 2),
                changedFiles());

        assertNull(result.rejectionReason());
        assertEquals(SERVICE_PATH, result.normalized().filePath());
    }

    @Test
    void resolvesUniqueSuffixToCanonicalPath() {
        ValidationResult result = validator.validate(
                finding("com/example/Service.java", PositionType.NEW, 0, 0, 1, 2), changedFiles());

        assertNull(result.rejectionReason());
        assertEquals(SERVICE_PATH, result.normalized().filePath());
    }

    @Test
    void rejectsAmbiguousSuffix() {
        ValidationResult result = validator.validate(
                finding("src/main/java/Foo.java", PositionType.NEW, 0, 0, 1, 1), changedFiles());

        assertNull(result.normalized());
        assertTrue(result.rejectionReason().toLowerCase().contains("ambiguous"));
        assertTrue(result.rejectionReason().contains("module-a"));
        assertTrue(result.rejectionReason().contains("module-b"));
    }

    @Test
    void matchesOldPathOfRenamedFileAndNormalizesToNewPath() {
        ValidationResult result = validator.validate(
                finding("old/Renamed.java", PositionType.NEW, 0, 0, 1, 2), changedFiles());

        assertNull(result.rejectionReason());
        assertEquals("new/Renamed.java", result.normalized().filePath());
    }

    @Test
    void rejectsNewLineOverflow() {
        ValidationResult result = validator.validate(
                finding(SERVICE_PATH, PositionType.NEW, 0, 0, 1, 99), changedFiles());

        assertNull(result.normalized());
        assertTrue(result.rejectionReason().toLowerCase().contains("new line"));
    }

    @Test
    void rejectsOldLineOverflow() {
        ValidationResult result = validator.validate(
                finding(SERVICE_PATH, PositionType.OLD, 1, 99, 0, 0), changedFiles());

        assertNull(result.normalized());
        assertTrue(result.rejectionReason().toLowerCase().contains("old line"));
    }

    @Test
    void rejectsLineEndBeforeLineStart() {
        ValidationResult result = validator.validate(
                finding(SERVICE_PATH, PositionType.NEW, 0, 0, 8, 3), changedFiles());

        assertNull(result.normalized());
        assertTrue(result.rejectionReason().toLowerCase().contains("start"));
    }

    @Test
    void rejectsNewPositionWhenNewContentIsUnavailable() {
        ValidationResult result = validator.validate(
                finding(DELETED_PATH, PositionType.NEW, 0, 0, 1, 1), changedFiles());

        assertNull(result.normalized());
        assertTrue(result.rejectionReason().toLowerCase().contains("unavailable"));
    }

    @Test
    void acceptsOldPositionOnDeletedFile() {
        ValidationResult result = validator.validate(
                finding(DELETED_PATH, PositionType.OLD, 2, 3, 0, 0), changedFiles());

        assertNull(result.rejectionReason());
        assertEquals(DELETED_PATH, result.normalized().filePath());
        assertEquals(PositionType.OLD, result.normalized().positionType());
        assertEquals(2, result.normalized().oldLineStart());
        assertEquals(3, result.normalized().oldLineEnd());
    }

    @Test
    void normalizesFileLevelFindingToZeroLines() {
        ValidationResult result = validator.validate(
                finding(SERVICE_PATH, PositionType.FILE, 2, 3, 4, 5), changedFiles());

        assertNull(result.rejectionReason());
        assertEquals(PositionType.FILE, result.normalized().positionType());
        assertEquals(0, result.normalized().oldLineStart());
        assertEquals(0, result.normalized().oldLineEnd());
        assertEquals(0, result.normalized().newLineStart());
        assertEquals(0, result.normalized().newLineEnd());
    }

    @Test
    void infersNewPositionWhenPositionTypeIsMissing() {
        ReviewResult candidate = new ReviewResult(
                "security", ReviewSeverity.MAJOR, "test", SERVICE_PATH,
                null, 0, 0, 1, 2, "t", "d", "s");

        ValidationResult result = validator.validate(candidate, changedFiles());

        assertNull(result.rejectionReason());
        assertEquals(PositionType.NEW, result.normalized().positionType());
    }

    @Test
    void neverMutatesTheInputResult() {
        ReviewResult input = finding("src\\main\\java\\com\\example\\Service.java",
                PositionType.NEW, 0, 0, 1, 2);

        validator.validate(input, changedFiles());

        assertEquals("src\\main\\java\\com\\example\\Service.java", input.filePath());
    }

    private static ReviewResult finding(String path, PositionType positionType,
                                        int oldStart, int oldEnd, int newStart, int newEnd) {
        return new ReviewResult("security", ReviewSeverity.MAJOR, "test", path,
                positionType, oldStart, oldEnd, newStart, newEnd, "title", "description", "suggestion");
    }

    private static List<ChangedFile> changedFiles() {
        String content = lines(12);
        return List.of(
                new ChangedFile(SERVICE_PATH, SERVICE_PATH, ChangeType.MODIFIED,
                        1, 1, "diff", content, content, false),
                new ChangedFile(DELETED_PATH, DELETED_PATH, ChangeType.DELETED,
                        0, 1, "diff", lines(6), null, false),
                new ChangedFile("module-a/src/main/java/Foo.java", "module-a/src/main/java/Foo.java",
                        ChangeType.MODIFIED, 1, 1, "diff", lines(4), lines(4), false),
                new ChangedFile("module-b/src/main/java/Foo.java", "module-b/src/main/java/Foo.java",
                        ChangeType.MODIFIED, 1, 1, "diff", lines(4), lines(4), false),
                new ChangedFile("old/Renamed.java", "new/Renamed.java", ChangeType.RENAMED,
                        1, 1, "diff", lines(6), lines(6), false));
    }

    private static String lines(int count) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(i -> "line " + i)
                .collect(Collectors.joining("\n"));
    }
}
