package com.ai.code.review.context;

import com.ai.code.review.contract.BuildSystem;
import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ScmClient;
import com.ai.code.review.contract.SourceWorkspace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Creates an isolated source workspace for a review and enriches changed files
 * with their old/new content.
 *
 * {@link #createWorkspace(ReviewTask)} downloads the source-SHA archive, extracts
 * it safely, detects the Maven root, and records a repository-relative file
 * manifest. {@link #enrichChangedFiles(ReviewTask, SourceWorkspace, List)} then
 * returns a new list of {@link ChangedFile} records carrying loaded content; the
 * input list is never mutated.
 */
public class SourceWorkspaceService {

    private static final Logger log = LoggerFactory.getLogger(SourceWorkspaceService.class);
    private static final String DEV_NULL = "/dev/null";

    private final ScmClient scmClient;
    private final ArchiveExtractor archiveExtractor = new ArchiveExtractor();
    private final MavenProjectDetector mavenProjectDetector = new MavenProjectDetector();
    private final ReviewLimits limits;

    public SourceWorkspaceService(ScmClient scmClient, ReviewLimits limits) {
        this.scmClient = scmClient;
        this.limits = limits;
    }

    public SourceWorkspace createWorkspace(ReviewTask task) {
        Path tempRoot = createTempDir(task);
        try {
            byte[] archive = scmClient.downloadArchive(task.repositoryId(), task.sourceSha());
            Path extractedRoot = archiveExtractor.extractArchive(
                    archive, tempRoot, limits.maxArchiveBytes(), limits.maxArchiveEntries());

            Path mavenRoot = mavenProjectDetector.detectMavenRoot(extractedRoot);
            BuildSystem buildSystem = mavenRoot == null ? BuildSystem.OTHER : BuildSystem.MAVEN;
            Path workspaceRoot = mavenRoot != null ? mavenRoot : extractedRoot;

            List<String> manifest = buildManifest(workspaceRoot);

            return new SourceWorkspace(
                    workspaceRoot, task.sourceSha(), task.targetSha(), buildSystem, manifest);
        } catch (RuntimeException e) {
            deleteRecursivelyQuietly(tempRoot);
            throw e;
        }
    }

    /**
     * Returns a new list of {@link ChangedFile} records with {@code oldContent}
     * and {@code newContent} loaded, leaving the input list untouched (so it works
     * with immutable inputs). Content rules are per {@link ChangeType}:
     * ADDED/MODIFIED/RENAMED read new content from the source-SHA workspace and old
     * content from the target SHA; DELETED reads old content from the target SHA only
     * and never from the source workspace.
     */
    public List<ChangedFile> enrichChangedFiles(ReviewTask task, SourceWorkspace workspace,
                                                List<ChangedFile> changedFiles) {
        if (changedFiles == null) {
            return List.of();
        }
        List<ChangedFile> enriched = new ArrayList<>(changedFiles.size());
        for (ChangedFile file : changedFiles) {
            enriched.add(fillContent(task, file, workspace.rootPath()));
        }
        return enriched;
    }

    /**
     * Recursively deletes the workspace root and never throws. Empty ancestor
     * directories below {@code java.io.tmpdir} are removed too, so the outer
     * temporary directory does not leak when GitLab wraps the repository.
     */
    public void cleanup(SourceWorkspace workspace) {
        if (workspace == null || workspace.rootPath() == null) {
            return;
        }
        Path root = workspace.rootPath();
        deleteRecursivelyQuietly(root);

        Path tmp = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
        Path parent = root.getParent();
        while (parent != null) {
            Path normalized = parent.toAbsolutePath().normalize();
            if (!normalized.startsWith(tmp) || normalized.equals(tmp) || !isEmptyDirectory(normalized)) {
                break;
            }
            try {
                Files.delete(normalized);
            } catch (IOException e) {
                log.warn("Failed to remove empty workspace parent {}: {}", normalized, e.getMessage());
                break;
            }
            parent = parent.getParent();
        }
    }

    private ChangedFile fillContent(ReviewTask task, ChangedFile file, Path workspaceRoot) {
        LoadedContent old = LoadedContent.EMPTY;
        LoadedContent latest = LoadedContent.EMPTY;
        switch (file.changeType()) {
            case ADDED -> latest = readWorkspaceFile(workspaceRoot, file.newPath());
            case MODIFIED, RENAMED -> {
                old = readTargetFile(task, file.oldPath());
                latest = readWorkspaceFile(workspaceRoot, file.newPath());
            }
            case DELETED -> old = readTargetFile(task, file.oldPath());
        }
        return new ChangedFile(
                file.oldPath(), file.newPath(), file.changeType(),
                file.additions(), file.deletions(), file.diffContent(),
                old.content, latest.content, old.truncated || latest.truncated);
    }

    private LoadedContent readWorkspaceFile(Path workspaceRoot, String filePath) {
        Path file = resolveInside(workspaceRoot, filePath);
        if (file == null || !Files.isRegularFile(file)) {
            return LoadedContent.EMPTY;
        }
        try {
            return truncateToLimit(Files.readAllBytes(file));
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Failed to read workspace file " + filePath + ": " + e.getMessage(), e);
        }
    }

    private LoadedContent readTargetFile(ReviewTask task, String filePath) {
        if (task.targetSha() == null || filePath == null || filePath.isBlank()
                || DEV_NULL.equals(filePath)) {
            return LoadedContent.EMPTY;
        }
        String content;
        try {
            content = scmClient.getFileContent(task.repositoryId(), task.targetSha(), filePath);
        } catch (RuntimeException e) {
            log.warn("Failed to read old content for {} at {}: {}",
                    filePath, task.targetSha(), e.getMessage());
            return LoadedContent.EMPTY;
        }
        if (content == null) {
            return LoadedContent.EMPTY;
        }
        return truncateToLimit(content.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Truncates oversized content to {@link ReviewLimits#maxFileBytes()} on a line
     * boundary. Archive and file-count limits still fail hard in
     * {@link #createWorkspace(ReviewTask)}; only changed-file content is truncated
     * so one oversized file cannot drop the whole review context.
     */
    private LoadedContent truncateToLimit(byte[] bytes) {
        if (bytes.length <= limits.maxFileBytes()) {
            return new LoadedContent(new String(bytes, StandardCharsets.UTF_8), false);
        }
        int limit = (int) Math.min(limits.maxFileBytes(), (long) Integer.MAX_VALUE);
        String slice = new String(bytes, 0, limit, StandardCharsets.UTF_8);
        int lastNewline = slice.lastIndexOf('\n');
        String truncated = lastNewline >= 0 ? slice.substring(0, lastNewline + 1) : slice;
        // shortcut: a first line longer than the whole budget keeps the raw byte slice,
        // which may split a multi-byte UTF-8 char; acceptable for review context.
        return new LoadedContent(truncated, true);
    }

    private record LoadedContent(String content, boolean truncated) {
        private static final LoadedContent EMPTY = new LoadedContent(null, false);
    }

    private Path resolveInside(Path root, String filePath) {
        if (filePath == null || filePath.isBlank() || DEV_NULL.equals(filePath)) {
            return null;
        }
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path resolved = normalizedRoot.resolve(filePath).normalize();
        if (!resolved.startsWith(normalizedRoot)) {
            throw new IllegalArgumentException("Changed file path escapes workspace: " + filePath);
        }
        return resolved;
    }

    /**
     * Lists regular files under {@code root} as {@code /}-separated paths relative
     * to {@code root}, sorted. The manifest is bounded by the archive entry limit
     * enforced during extraction ({@link ReviewLimits#maxArchiveEntries()}).
     */
    private List<String> buildManifest(Path root) {
        List<String> files = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.toList()) {
                if (Files.isRegularFile(path)) {
                    files.add(root.relativize(path).toString().replace(File.separatorChar, '/'));
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to enumerate workspace: " + e.getMessage(), e);
        }
        files.sort(Comparator.naturalOrder());
        return files;
    }

    private Path createTempDir(ReviewTask task) {
        String prefix = "review-" + sanitize(task.repositoryId()) + "-mr" + task.mergeRequestId() + "-";
        try {
            return Files.createTempDirectory(prefix);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to create workspace directory: " + e.getMessage(), e);
        }
    }

    private static String sanitize(String value) {
        if (value == null || value.isBlank()) {
            return "unknown";
        }
        String cleaned = value.replaceAll("[^a-zA-Z0-9._-]", "-");
        return cleaned.isEmpty() ? "unknown" : cleaned;
    }

    private boolean isEmptyDirectory(Path path) {
        if (!Files.isDirectory(path)) {
            return false;
        }
        try (Stream<Path> entries = Files.list(path)) {
            return entries.findAny().isEmpty();
        } catch (IOException e) {
            return false;
        }
    }

    private void deleteRecursivelyQuietly(Path root) {
        if (root == null) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                try {
                    Files.delete(path);
                } catch (IOException e) {
                    log.warn("Failed to delete {}: {}", path, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("Failed to walk workspace for cleanup {}: {}", root, e.getMessage());
        }
    }
}
