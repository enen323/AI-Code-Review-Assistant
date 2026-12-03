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
 * Creates an isolated source workspace for a review: downloads the source-SHA
 * archive, extracts it safely, detects the Maven root, records a repository-relative
 * file manifest, and fills {@link ChangedFile} old/new content.
 *
 * The {@code changedFiles} list passed in must be mutable; each entry is replaced
 * with a new immutable {@link ChangedFile} carrying the loaded content.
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

    public SourceWorkspace createWorkspace(ReviewTask task, List<ChangedFile> changedFiles) {
        Path tempRoot = createTempDir(task);
        try {
            byte[] archive = scmClient.downloadArchive(task.repositoryId(), task.sourceSha());
            Path extractedRoot = archiveExtractor.extractArchive(
                    archive, tempRoot, limits.maxArchiveBytes(), limits.maxArchiveEntries());

            Path mavenRoot = mavenProjectDetector.detectMavenRoot(extractedRoot);
            BuildSystem buildSystem = mavenRoot == null ? BuildSystem.OTHER : BuildSystem.MAVEN;
            Path workspaceRoot = mavenRoot != null ? mavenRoot : extractedRoot;

            List<String> manifest = buildManifest(workspaceRoot, limits.maxArchiveEntries());
            fillChangedFiles(task, changedFiles, workspaceRoot);

            return new SourceWorkspace(
                    workspaceRoot, task.sourceSha(), task.targetSha(), buildSystem, manifest);
        } catch (RuntimeException e) {
            deleteRecursivelyQuietly(tempRoot);
            throw e;
        }
    }

    /**
     * Recursively deletes the workspace root and never throws. Empty ancestor
     * directories up to {@code java.io.tmpdir} are removed too, so the outer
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
            if (normalized.equals(tmp) || !isEmptyDirectory(normalized)) {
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

    private void fillChangedFiles(ReviewTask task, List<ChangedFile> changedFiles, Path workspaceRoot) {
        if (changedFiles == null) {
            return;
        }
        for (int i = 0; i < changedFiles.size(); i++) {
            changedFiles.set(i, fillContent(task, changedFiles.get(i), workspaceRoot));
        }
    }

    private ChangedFile fillContent(ReviewTask task, ChangedFile file, Path workspaceRoot) {
        String oldContent = null;
        String newContent = null;
        switch (file.changeType()) {
            case ADDED -> newContent = readWorkspaceFile(workspaceRoot, file.newPath());
            case MODIFIED, RENAMED -> {
                oldContent = readTargetFile(task, file.oldPath());
                newContent = readWorkspaceFile(workspaceRoot, file.newPath());
            }
            case DELETED -> oldContent = readTargetFile(task, file.oldPath());
        }
        return new ChangedFile(
                file.oldPath(), file.newPath(), file.changeType(),
                file.additions(), file.deletions(), file.diffContent(),
                oldContent, newContent);
    }

    private String readWorkspaceFile(Path workspaceRoot, String filePath) {
        Path file = resolveInside(workspaceRoot, filePath);
        if (file == null || !Files.isRegularFile(file)) {
            return null;
        }
        try {
            enforceFileByteLimit(Files.size(file), filePath);
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Failed to read workspace file " + filePath + ": " + e.getMessage(), e);
        }
    }

    private String readTargetFile(ReviewTask task, String filePath) {
        if (task.targetSha() == null || filePath == null || filePath.isBlank()
                || DEV_NULL.equals(filePath)) {
            return null;
        }
        String content;
        try {
            content = scmClient.getFileContent(task.repositoryId(), task.targetSha(), filePath);
        } catch (RuntimeException e) {
            log.warn("Failed to read old content for {} at {}: {}",
                    filePath, task.targetSha(), e.getMessage());
            return null;
        }
        if (content == null) {
            return null;
        }
        enforceFileByteLimit(content.getBytes(StandardCharsets.UTF_8).length, filePath);
        return content;
    }

    private void enforceFileByteLimit(long bytes, String filePath) {
        if (bytes > limits.maxFileBytes()) {
            throw new IllegalStateException(
                    "File " + filePath + " exceeds " + limits.maxFileBytes() + " bytes: " + bytes);
        }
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

    private List<String> buildManifest(Path root, int maxFiles) {
        List<String> files = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.toList()) {
                if (Files.isRegularFile(path)) {
                    files.add(root.relativize(path).toString().replace(File.separatorChar, '/'));
                    if (files.size() > maxFiles) {
                        throw new IllegalStateException(
                                "Workspace file count exceeds " + maxFiles);
                    }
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
