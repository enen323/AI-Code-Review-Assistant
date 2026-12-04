package com.ai.code.review.agent;

import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.PositionType;
import com.ai.code.review.contract.ReviewResult;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The single validation point for findings produced by an LLM.
 *
 * Normalizes a path, matches it against the changed files, validates the line
 * range against the real source-SHA or target-SHA content, and returns a
 * normalized copy. A finding that cannot be trusted is rejected with a specific
 * reason; it is never repaired with guessed content.
 */
public final class ReviewResultValidator {

    public ValidationResult validate(ReviewResult result, List<ChangedFile> changedFiles) {
        if (result == null) {
            return ValidationResult.rejected("null finding");
        }
        if (result.severity() == null) {
            // An LLM that omits severity leaves it null; aggregation sorts by severity and would NPE.
            return ValidationResult.rejected("missing severity");
        }
        String rawPath = result.filePath();
        if (rawPath == null || rawPath.isBlank()) {
            return ValidationResult.rejected("blank file path");
        }
        if (rawPath.startsWith("\\\\") || rawPath.startsWith("//")) {
            return ValidationResult.rejected("UNC path not allowed: " + rawPath);
        }
        if (rawPath.startsWith("/") || rawPath.matches("^[A-Za-z]:.*")) {
            return ValidationResult.rejected("absolute path not allowed: " + rawPath);
        }

        String path = normalize(rawPath);
        for (String segment : path.split("/")) {
            if ("..".equals(segment)) {
                return ValidationResult.rejected("path traversal segment '..' not allowed: " + rawPath);
            }
        }
        if (changedFiles == null || changedFiles.isEmpty()) {
            return ValidationResult.rejected("no changed files to match path: " + rawPath);
        }

        PositionType positionType = positionType(result);
        List<ChangedFile> matched = match(path, changedFiles);
        if (matched.isEmpty()) {
            return ValidationResult.rejected("hallucinated file path: " + rawPath
                    + " (not in changed files)");
        }
        if (matched.size() > 1) {
            return ValidationResult.rejected("ambiguous file path: " + rawPath
                    + " matches " + candidatePaths(matched));
        }

        ChangedFile file = matched.getFirst();
        String canonicalPath = targetPath(file, positionType);
        return validateLines(result, positionType, file, canonicalPath);
    }

    private ValidationResult validateLines(ReviewResult result, PositionType positionType,
                                           ChangedFile file, String canonicalPath) {
        int oldStart = 0;
        int oldEnd = 0;
        int newStart = 0;
        int newEnd = 0;

        switch (positionType) {
            case NEW -> {
                if (file.newContent() == null) {
                    return ValidationResult.rejected("new content unavailable for " + canonicalPath);
                }
                int lines = lineCount(file.newContent());
                newStart = result.newLineStart();
                newEnd = result.newLineEnd();
                if (newStart < 1) {
                    return ValidationResult.rejected("new line start must be >= 1 for " + canonicalPath);
                }
                if (newEnd < newStart) {
                    return ValidationResult.rejected("new line end " + newEnd
                            + " is before start " + newStart + " for " + canonicalPath);
                }
                if (newEnd > lines) {
                    return ValidationResult.rejected("new line range " + newStart + "-" + newEnd
                            + " exceeds file length " + lines + " for " + canonicalPath);
                }
            }
            case OLD -> {
                if (file.changeType() == ChangeType.ADDED) {
                    return ValidationResult.rejected("old-position finding on added file: " + canonicalPath);
                }
                if (file.oldContent() == null) {
                    return ValidationResult.rejected("old content unavailable for " + canonicalPath);
                }
                int lines = lineCount(file.oldContent());
                oldStart = result.oldLineStart();
                oldEnd = result.oldLineEnd();
                if (oldStart < 1) {
                    return ValidationResult.rejected("old line start must be >= 1 for " + canonicalPath);
                }
                if (oldEnd < oldStart) {
                    return ValidationResult.rejected("old line end " + oldEnd
                            + " is before start " + oldStart + " for " + canonicalPath);
                }
                if (oldEnd > lines) {
                    return ValidationResult.rejected("old line range " + oldStart + "-" + oldEnd
                            + " exceeds file length " + lines + " for " + canonicalPath);
                }
            }
            case FILE -> {
                // Whole-file findings never carry a line position.
            }
        }

        return ValidationResult.accepted(new ReviewResult(
                result.agentId(),
                result.severity(),
                result.category(),
                canonicalPath,
                positionType,
                oldStart,
                oldEnd,
                newStart,
                newEnd,
                result.title(),
                result.description(),
                result.suggestion()));
    }

    private List<ChangedFile> match(String normalizedPath, List<ChangedFile> changedFiles) {
        LinkedHashSet<ChangedFile> exact = new LinkedHashSet<>();
        for (ChangedFile file : changedFiles) {
            if (pathsOf(file).contains(normalizedPath)) {
                exact.add(file);
            }
        }
        if (!exact.isEmpty()) {
            return List.copyOf(exact);
        }

        List<ChangedFile> suffix = new ArrayList<>();
        LinkedHashSet<String> seenPaths = new LinkedHashSet<>();
        for (ChangedFile file : changedFiles) {
            for (String candidate : pathsOf(file)) {
                if (candidate.endsWith("/" + normalizedPath) && seenPaths.add(candidate)) {
                    suffix.add(file);
                    break;
                }
            }
        }
        return suffix;
    }

    private static List<String> pathsOf(ChangedFile file) {
        LinkedHashSet<String> paths = new LinkedHashSet<>(2);
        if (file.newPath() != null) {
            paths.add(file.newPath());
        }
        if (file.oldPath() != null) {
            paths.add(file.oldPath());
        }
        return List.copyOf(paths);
    }

    private List<String> candidatePaths(List<ChangedFile> files) {
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        for (ChangedFile file : files) {
            paths.addAll(pathsOf(file));
        }
        return List.copyOf(paths);
    }

    private static String targetPath(ChangedFile file, PositionType positionType) {
        if (positionType == PositionType.OLD) {
            return file.oldPath();
        }
        return file.newPath() != null ? file.newPath() : file.oldPath();
    }

    private static String normalize(String rawPath) {
        String path = rawPath.replace('\\', '/');
        while (path.startsWith("./")) {
            path = path.substring(2);
        }
        return path.replaceAll("/{2,}", "/");
    }

    private static PositionType positionType(ReviewResult result) {
        if (result.positionType() != null) {
            return result.positionType();
        }
        if (result.newLineStart() > 0 || result.newLineEnd() > 0) {
            return PositionType.NEW;
        }
        if (result.oldLineStart() > 0 || result.oldLineEnd() > 0) {
            return PositionType.OLD;
        }
        return PositionType.FILE;
    }

    private static int lineCount(String content) {
        if (content.isEmpty()) {
            return 0;
        }
        int count = 1;
        for (int i = 0; i < content.length(); i++) {
            if (content.charAt(i) == '\n') {
                count++;
            }
        }
        return content.charAt(content.length() - 1) == '\n' ? count - 1 : count;
    }
}
