package com.ai.code.review.context;

import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.CodeContext;
import com.ai.code.review.contract.DependencyEdgeType;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ScmClient;
import com.ai.code.review.contract.SourceWorkspace;
import com.ai.code.review.contract.TriggerEvent;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Acceptance tests for the real F-04 {@link ContextBuilder}: isolated workspace,
 * changed-file contents, hunk windows, one-hop related files, and a bounded
 * dependency graph. Fixtures are small text files under
 * {@code src/test/resources/fixtures/context}; archives are built in-memory.
 */
class ContextBuilderTest {

    private static final String FIXTURES = "src/test/resources/fixtures/context";

    private ScmClient scmClient;

    @BeforeEach
    void setUp() {
        scmClient = mock(ScmClient.class);
    }

    @Test
    void buildResolvesSamePackageHelperIntoRelatedFileAndGraph() throws IOException {
        String servicePath = "module-a/src/main/java/a/Service.java";
        String helperPath = "module-a/src/main/java/a/Helper.java";
        stubFiles(List.of(serviceChangedFile()));
        when(scmClient.downloadArchive("123", "source-sha"))
                .thenReturn(archive("multi-module-maven"));

        CodeContext context = builder(ReviewLimits.defaults()).build(task());

        ChangedFile service = context.changedFiles().get(0);
        assertEquals(servicePath, service.newPath());
        String serviceContent = readFixture("multi-module-maven", servicePath);
        String helperContent = readFixture("multi-module-maven", helperPath);
        assertEquals(serviceContent, service.newContent());

        assertFalse(context.contextWindows().isEmpty(), "expected a hunk window");
        var window = context.contextWindows().get(0);
        assertEquals(servicePath, window.filePath());
        assertEquals(1, window.startLine());
        assertEquals(10, window.endLine());
        assertTrue(window.truncated(), "clamped window must be marked truncated");
        assertEquals(serviceContent.lines().toList(), window.lines());

        assertTrue(context.relatedFiles().stream().anyMatch(r ->
                        r.filePath().equals(helperPath)
                                && DependencyEdgeType.SAME_PACKAGE.equals(r.relation())
                                && r.content().equals(helperContent)),
                "expected Helper.java as a related file, got: " + context.relatedFiles());

        assertTrue(context.dependencyGraph().nodes().containsAll(
                        List.of(servicePath, helperPath)));
        assertTrue(context.dependencyGraph().edges().stream().anyMatch(e ->
                        e.source().equals(servicePath)
                                && e.target().equals(helperPath)
                                && e.type() == DependencyEdgeType.SAME_PACKAGE),
                "expected a SAME_PACKAGE edge, got: " + context.dependencyGraph().edges());

        assertTrue(context.astSupported());
    }

    @Test
    void buildResolvesCrossModuleImport() throws IOException {
        String clientPath = "module-b/src/main/java/b/Client.java";
        String helperPath = "module-a/src/main/java/a/Helper.java";
        ChangedFile client = new ChangedFile(
                clientPath, clientPath, ChangeType.MODIFIED, 1, 1,
                "@@ -1,1 +1,1 @@\n import a.Helper;\n", null, null, false);
        stubFiles(List.of(client));
        when(scmClient.downloadArchive("123", "source-sha"))
                .thenReturn(archive("multi-module-maven"));

        CodeContext context = builder(ReviewLimits.defaults()).build(task());

        assertTrue(context.dependencyGraph().edges().stream().anyMatch(e ->
                        e.source().equals(clientPath)
                                && e.target().equals(helperPath)
                                && e.type() == DependencyEdgeType.IMPORT),
                "expected a cross-module IMPORT edge, got: " + context.dependencyGraph().edges());
        assertTrue(context.relatedFiles().stream().anyMatch(r ->
                r.filePath().equals(helperPath)));
    }

    @Test
    void buildReportsAmbiguousReferenceWithoutInventingNode() throws IOException {
        String servicePath = "module-a/src/main/java/a/Service.java";
        ChangedFile service = new ChangedFile(
                servicePath, servicePath, ChangeType.MODIFIED, 0, 0,
                "@@ -1,1 +1,1 @@\n package a;\n", null, null, false);
        stubFiles(List.of(service));
        when(scmClient.downloadArchive("123", "source-sha"))
                .thenReturn(archive("ambiguous-maven"));

        CodeContext context = builder(ReviewLimits.defaults()).build(task());

        assertTrue(context.diagnostics().stream().anyMatch(d -> d.contains("Ambiguous reference 'Util'")),
                "expected an ambiguity diagnostic, got: " + context.diagnostics());
        assertTrue(context.dependencyGraph().edges().stream()
                        .noneMatch(e -> e.target().endsWith("Util.java")),
                "ambiguous reference must not invent an edge");
    }

    @Test
    void buildKeepsTextContextOnAstParseFailure() throws IOException {
        String brokenPath = "src/main/java/Broken.java";
        ChangedFile broken = new ChangedFile(
                brokenPath, brokenPath, ChangeType.MODIFIED, 1, 0,
                "@@ -1,1 +1,1 @@\n this is not valid java\n", null, null, false);
        stubFiles(List.of(broken));
        when(scmClient.downloadArchive("123", "source-sha"))
                .thenReturn(archive("broken-maven"));

        CodeContext context = builder(ReviewLimits.defaults()).build(task());

        assertEquals(readFixture("broken-maven", brokenPath), context.changedFiles().get(0).newContent());
        assertFalse(context.contextWindows().isEmpty(), "real text context must be retained");
        assertFalse(context.astSupported());
        assertTrue(context.diagnostics().stream().anyMatch(d -> d.contains("AST parse failed for " + brokenPath)),
                "expected an AST parse-failure diagnostic, got: " + context.diagnostics());
    }

    @Test
    void buildKeepsOversizedFileWithWindowAndDiagnostic() throws IOException {
        String bigPath = "src/main/java/Big.java";
        ChangedFile big = new ChangedFile(
                bigPath, bigPath, ChangeType.MODIFIED, 0, 0,
                "@@ -1,1 +1,1 @@\n line1\n", null, null, false);
        stubFiles(List.of(big));
        when(scmClient.downloadArchive("123", "source-sha"))
                .thenReturn(archive("big-maven"));
        ReviewLimits limits = limits(64L * 1024 * 1024, 10_000, 12, 10, 10, 20, 500, 2000);

        CodeContext context = builder(limits).build(task());

        ChangedFile changed = context.changedFiles().get(0);
        assertTrue(changed.truncated(), "oversized changed file must be marked truncated");
        assertEquals("line1\nline2\n", changed.newContent());
        assertNotNull(context.sourceWorkspace(), "workspace must be kept for a truncated file");
        assertFalse(context.contextWindows().isEmpty(), "expected a window over truncated content");
        assertTrue(context.contextWindows().get(0).truncated(),
                "window over truncated content must be marked truncated");
        assertTrue(context.diagnostics().stream().anyMatch(d -> d.contains("content truncated for " + bigPath)),
                "expected a truncation diagnostic, got: " + context.diagnostics());
    }

    @Test
    void buildBoundsGraphNodes() {
        List<ChangedFile> three = List.of(
                new ChangedFile("a/A.java", "a/A.java", ChangeType.MODIFIED, 0, 0, "", null, null, false),
                new ChangedFile("b/B.java", "b/B.java", ChangeType.MODIFIED, 0, 0, "", null, null, false),
                new ChangedFile("c/C.java", "c/C.java", ChangeType.MODIFIED, 0, 0, "", null, null, false));
        stubFiles(three);
        // No archive stubbed: workspace build fails gracefully and still yields changed-file nodes.
        ReviewLimits limits = limits(64L * 1024 * 1024, 10_000, 2L * 1024 * 1024,
                10, 10, 20, 2, 2_000);

        CodeContext context = builder(limits).build(task());

        assertEquals(2, context.dependencyGraph().nodes().size());
        assertTrue(context.diagnostics().stream().anyMatch(d -> d.contains("node limit (2)")),
                "expected a node-limit diagnostic, got: " + context.diagnostics());
    }

    @Test
    void buildBoundsGraphEdges() throws IOException {
        String servicePath = "module-a/src/main/java/a/Service.java";
        stubFiles(List.of(serviceChangedFile()));
        when(scmClient.downloadArchive("123", "source-sha"))
                .thenReturn(archive("multi-module-maven"));
        ReviewLimits limits = limits(64L * 1024 * 1024, 10_000, 2L * 1024 * 1024,
                10, 10, 20, 500, 0);

        CodeContext context = builder(limits).build(task());

        assertTrue(context.dependencyGraph().edges().isEmpty());
        assertTrue(context.diagnostics().stream().anyMatch(d -> d.contains("edge limit (0)")),
                "expected an edge-limit diagnostic, got: " + context.diagnostics());
    }

    @Test
    void buildPreservesRenameMappingIntoWindows() throws IOException {
        String oldPath = "src/main/java/a/Old.java";
        String newPath = "src/main/java/a/New.java";
        ChangedFile renamed = new ChangedFile(
                oldPath, newPath, ChangeType.RENAMED, 1, 1,
                "@@ -1,1 +1,1 @@\n package a;\n", null, null, false);
        stubFiles(List.of(renamed));
        when(scmClient.downloadArchive("123", "source-sha"))
                .thenReturn(archive("rename-maven"));
        when(scmClient.getFileContent("123", "target-sha", oldPath))
                .thenReturn("package a;\npublic class Old {}\n");

        CodeContext context = builder(ReviewLimits.defaults()).build(task());

        ChangedFile changed = context.changedFiles().get(0);
        assertEquals(oldPath, changed.oldPath());
        assertEquals(newPath, changed.newPath());
        assertEquals("package a;\npublic class Old {}\n", changed.oldContent());
        assertEquals(readFixture("rename-maven", newPath), changed.newContent());

        assertFalse(context.contextWindows().isEmpty());
        assertEquals(newPath, context.contextWindows().get(0).filePath());
    }

    @Test
    void buildCleansWorkspaceWhenPostCreationStepThrows() throws IOException {
        stubFiles(List.of(serviceChangedFile()));
        when(scmClient.downloadArchive("123", "source-sha"))
                .thenReturn(archive("multi-module-maven"));
        ReviewLimits limits = ReviewLimits.defaults();
        SourceWorkspace[] created = new SourceWorkspace[1];
        SourceWorkspaceService workspaceService = new SourceWorkspaceService(scmClient, limits) {
            @Override
            public SourceWorkspace createWorkspace(ReviewTask task) {
                SourceWorkspace workspace = super.createWorkspace(task);
                created[0] = workspace;
                return workspace;
            }
        };
        GitDiffParser failingParser = mock(GitDiffParser.class);
        when(failingParser.parseDiff(any(), any()))
                .thenThrow(new IllegalStateException("parse boom"));
        ContextBuilder builder = new ContextBuilder(failingParser, scmClient, workspaceService, limits,
                new ContextWindowBuilder(failingParser, limits), new JavaAstAnalyzer(),
                new RelatedFileResolver(new JavaAstAnalyzer(), limits));

        assertThrows(IllegalStateException.class, () -> builder.build(task()));

        assertNotNull(created[0], "workspace must have been created before the failing step");
        assertFalse(Files.exists(created[0].rootPath()),
                "a failing post-creation step must clean up its workspace");
    }

    private ChangedFile serviceChangedFile() {
        String path = "module-a/src/main/java/a/Service.java";
        String diff = """
                diff --git a/module-a/src/main/java/a/Service.java b/module-a/src/main/java/a/Service.java
                --- a/module-a/src/main/java/a/Service.java
                +++ b/module-a/src/main/java/a/Service.java
                @@ -7,4 +7,4 @@
                     public String run() {
                -        return helper.help();
                +        return helper.help().trim();
                     }
                 }
                """;
        return new ChangedFile(path, path, ChangeType.MODIFIED, 1, 1, diff, null, null, false);
    }

    private void stubFiles(List<ChangedFile> files) {
        when(scmClient.getMergeRequestFiles("123", 42, "source-sha", "target-sha"))
                .thenReturn(files);
    }

    private ReviewTask task() {
        return new ReviewTask(
                "gitlab", "123", "group/project", 42,
                "Title", "Description", "feature/x", "main",
                "source-sha", "target-sha", TriggerEvent.GITLAB_MR_OPEN);
    }

    private ContextBuilder builder(ReviewLimits limits) {
        GitDiffParser diffParser = new GitDiffParser();
        SourceWorkspaceService workspaceService = new SourceWorkspaceService(scmClient, limits);
        ContextWindowBuilder windowBuilder = new ContextWindowBuilder(diffParser, limits);
        JavaAstAnalyzer astAnalyzer = new JavaAstAnalyzer();
        RelatedFileResolver resolver = new RelatedFileResolver(astAnalyzer, limits);
        return new ContextBuilder(diffParser, scmClient, workspaceService, limits,
                windowBuilder, astAnalyzer, resolver);
    }

    private static ReviewLimits limits(long maxArchiveBytes, int maxArchiveEntries, long maxFileBytes,
                                       int before, int after, int maxRelated, int maxNodes, int maxEdges) {
        return new ReviewLimits(maxArchiveBytes, maxArchiveEntries, maxFileBytes, before, after,
                maxRelated, maxNodes, maxEdges, Duration.ofMinutes(10), 4);
    }

    private static String readFixture(String dir, String relativePath) throws IOException {
        return Files.readString(Path.of(FIXTURES, dir, relativePath), StandardCharsets.UTF_8);
    }

    private static byte[] archive(String dir) throws IOException {
        Path source = Path.of(FIXTURES, dir);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GzipCompressorOutputStream gz = new GzipCompressorOutputStream(bos);
             TarArchiveOutputStream tar = new TarArchiveOutputStream(gz)) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
            addDir(tar, "repo");
            try (Stream<Path> paths = Files.walk(source)) {
                for (Path path : paths.toList()) {
                    if (!Files.isRegularFile(path)) {
                        continue;
                    }
                    String name = "repo/" + source.relativize(path).toString().replace('\\', '/');
                    byte[] content = Files.readAllBytes(path);
                    TarArchiveEntry entry = new TarArchiveEntry(name);
                    entry.setSize(content.length);
                    tar.putArchiveEntry(entry);
                    tar.write(content);
                    tar.closeArchiveEntry();
                }
            }
            tar.finish();
        }
        return bos.toByteArray();
    }

    private static void addDir(TarArchiveOutputStream tar, String name) throws IOException {
        TarArchiveEntry entry = new TarArchiveEntry(name + "/");
        tar.putArchiveEntry(entry);
        tar.closeArchiveEntry();
    }
}
