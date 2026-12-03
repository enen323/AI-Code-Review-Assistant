package com.ai.code.review.context;

import com.ai.code.review.contract.BuildSystem;
import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ScmClient;
import com.ai.code.review.contract.SourceWorkspace;
import com.ai.code.review.contract.TriggerEvent;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link SourceWorkspaceService}: isolated workspace creation, content
 * loading, rename/deleted handling, manifest bounds, and cleanup.
 */
class SourceWorkspaceServiceTest {

    @Test
    void fullCreateDownloadsExtractsAndLoadsContents() throws Exception {
        ScmClient scmClient = mock(ScmClient.class);
        byte[] archive = tarGz(
                dir("repo"),
                file("repo/pom.xml", "<project/>"),
                file("repo/src/main/java/App.java", "class App {}"),
                file("repo/src/main/java/Helper.java", "class Helper {}"));
        when(scmClient.downloadArchive("123", "source-sha")).thenReturn(archive);
        when(scmClient.getFileContent("123", "target-sha", "src/main/java/App.java"))
                .thenReturn("old app");

        SourceWorkspaceService service = new SourceWorkspaceService(scmClient, ReviewLimits.defaults());
        ReviewTask task = task();
        ChangedFile app = changed("src/main/java/App.java", "src/main/java/App.java", ChangeType.MODIFIED);
        ChangedFile helper = changed("/dev/null", "src/main/java/Helper.java", ChangeType.ADDED);
        List<ChangedFile> changedFiles = new ArrayList<>(List.of(app, helper));

        SourceWorkspace workspace = service.createWorkspace(task, changedFiles);

        assertEquals(BuildSystem.MAVEN, workspace.buildSystem());
        assertEquals("source-sha", workspace.sourceSha());
        assertEquals("target-sha", workspace.targetSha());
        assertTrue(Files.isRegularFile(workspace.rootPath().resolve("pom.xml")));
        assertEquals(List.of("pom.xml", "src/main/java/App.java", "src/main/java/Helper.java"),
                workspace.files());

        ChangedFile updatedApp = changedFiles.get(0);
        assertEquals("old app", updatedApp.oldContent());
        assertEquals("class App {}", updatedApp.newContent());

        ChangedFile updatedHelper = changedFiles.get(1);
        assertNull(updatedHelper.oldContent());
        assertEquals("class Helper {}", updatedHelper.newContent());

        verify(scmClient).downloadArchive("123", "source-sha");
    }

    @Test
    void deletedFileLoadsOldContentFromTargetSha() throws Exception {
        ScmClient scmClient = mock(ScmClient.class);
        byte[] archive = tarGz(
                dir("repo"),
                file("repo/pom.xml", "<project/>"));
        when(scmClient.downloadArchive("123", "source-sha")).thenReturn(archive);
        when(scmClient.getFileContent("123", "target-sha", "src/main/java/Gone.java"))
                .thenReturn("deleted old content");

        SourceWorkspaceService service = new SourceWorkspaceService(scmClient, ReviewLimits.defaults());
        ChangedFile deleted = changed("src/main/java/Gone.java", "/dev/null", ChangeType.DELETED);
        List<ChangedFile> changedFiles = new ArrayList<>(List.of(deleted));

        service.createWorkspace(task(), changedFiles);

        ChangedFile updated = changedFiles.get(0);
        assertEquals("deleted old content", updated.oldContent());
        assertNull(updated.newContent());
        assertEquals("src/main/java/Gone.java", updated.oldPath());
        assertEquals("/dev/null", updated.newPath());
        verify(scmClient).getFileContent("123", "target-sha", "src/main/java/Gone.java");
    }

    @Test
    void renamePreservesOldAndNewPathsAndContents() throws Exception {
        ScmClient scmClient = mock(ScmClient.class);
        byte[] archive = tarGz(
                dir("repo"),
                file("repo/pom.xml", "<project/>"),
                file("repo/src/main/java/New.java", "class New {}"));
        when(scmClient.downloadArchive("123", "source-sha")).thenReturn(archive);
        when(scmClient.getFileContent("123", "target-sha", "src/main/java/Old.java"))
                .thenReturn("class Old {}");

        SourceWorkspaceService service = new SourceWorkspaceService(scmClient, ReviewLimits.defaults());
        ChangedFile renamed = changed("src/main/java/Old.java", "src/main/java/New.java", ChangeType.RENAMED);
        List<ChangedFile> changedFiles = new ArrayList<>(List.of(renamed));

        service.createWorkspace(task(), changedFiles);

        ChangedFile updated = changedFiles.get(0);
        assertEquals("src/main/java/Old.java", updated.oldPath());
        assertEquals("src/main/java/New.java", updated.newPath());
        assertEquals("class Old {}", updated.oldContent());
        assertEquals("class New {}", updated.newContent());
    }

    @Test
    void distinguishesNullFromEmptyContent() throws Exception {
        ScmClient scmClient = mock(ScmClient.class);
        byte[] archive = tarGz(
                dir("repo"),
                file("repo/pom.xml", "<project/>"),
                file("repo/src/main/java/Empty.java", ""));
        when(scmClient.downloadArchive("123", "source-sha")).thenReturn(archive);
        when(scmClient.getFileContent("123", "target-sha", "src/main/java/Missing.java"))
                .thenReturn(null);

        SourceWorkspaceService service = new SourceWorkspaceService(scmClient, ReviewLimits.defaults());
        ChangedFile empty = changed("src/main/java/Empty.java", "src/main/java/Empty.java", ChangeType.MODIFIED);
        ChangedFile missing = changed("src/main/java/Missing.java", "src/main/java/Missing.java", ChangeType.MODIFIED);
        List<ChangedFile> changedFiles = new ArrayList<>(List.of(empty, missing));

        service.createWorkspace(task(), changedFiles);

        assertEquals("", changedFiles.get(0).newContent());
        assertNotNull(changedFiles.get(0).newContent());
        assertNull(changedFiles.get(1).newContent());
    }

    @Test
    void fileManifestIsBoundedAndRepositoryRelative() throws Exception {
        ScmClient scmClient = mock(ScmClient.class);
        byte[] archive = tarGz(
                dir("repo"),
                file("repo/pom.xml", "<project/>"),
                file("repo/src/A.java", "class A {}"),
                file("repo/src/B.java", "class B {}"));
        when(scmClient.downloadArchive("123", "source-sha")).thenReturn(archive);

        SourceWorkspaceService service = new SourceWorkspaceService(scmClient, ReviewLimits.defaults());

        SourceWorkspace workspace = service.createWorkspace(task(), new ArrayList<>());

        assertEquals(List.of("pom.xml", "src/A.java", "src/B.java"), workspace.files());
    }

    @Test
    void createFailsWhenArchiveExceedsEntryLimit() throws Exception {
        ScmClient scmClient = mock(ScmClient.class);
        byte[] archive = tarGz(
                file("a.txt", "a"),
                file("b.txt", "b"),
                file("c.txt", "c"));
        when(scmClient.downloadArchive("123", "source-sha")).thenReturn(archive);

        ReviewLimits limits = new ReviewLimits(
                1024 * 1024, 2, 1024 * 1024, 10, 10, 20, 500, 2000,
                Duration.ofMinutes(10), 4);
        SourceWorkspaceService service = new SourceWorkspaceService(scmClient, limits);

        assertThrows(IllegalStateException.class,
                () -> service.createWorkspace(task(), new ArrayList<>()));
    }

    @Test
    void cleanupRemovesWorkspaceDirectory() throws Exception {
        ScmClient scmClient = mock(ScmClient.class);
        byte[] archive = tarGz(
                dir("repo"),
                file("repo/pom.xml", "<project/>"));
        when(scmClient.downloadArchive("123", "source-sha")).thenReturn(archive);

        SourceWorkspaceService service = new SourceWorkspaceService(scmClient, ReviewLimits.defaults());
        SourceWorkspace workspace = service.createWorkspace(task(), new ArrayList<>());
        Path root = workspace.rootPath();
        assertTrue(Files.exists(root));

        service.cleanup(workspace);

        assertFalse(Files.exists(root));
    }

    private static ReviewTask task() {
        return new ReviewTask(
                "gitlab", "123", "group/project", 42,
                "Title", "Description", "feature/x", "main",
                "source-sha", "target-sha", TriggerEvent.GITLAB_MR_OPEN);
    }

    private static ChangedFile changed(String oldPath, String newPath, ChangeType type) {
        return new ChangedFile(oldPath, newPath, type, 0, 0, "diff", null, null);
    }

    private static byte[] tarGz(Spec... specs) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GzipCompressorOutputStream gz = new GzipCompressorOutputStream(bos);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(gz)) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            for (Spec spec : specs) {
                TarArchiveEntry entry = new TarArchiveEntry(
                        spec.directory() ? spec.name() + "/" : spec.name());
                if (spec.content() != null) {
                    entry.setSize(spec.content().length);
                }
                tar.putArchiveEntry(entry);
                if (spec.content() != null) {
                    tar.write(spec.content());
                }
                tar.closeArchiveEntry();
            }
            tar.finish();
        }
        return bos.toByteArray();
    }

    private record Spec(String name, byte[] content, boolean directory) {}

    private static Spec dir(String name) {
        return new Spec(name, null, true);
    }

    private static Spec file(String name, String content) {
        return new Spec(name, content.getBytes(StandardCharsets.UTF_8), false);
    }
}
