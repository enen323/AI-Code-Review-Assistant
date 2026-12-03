package com.ai.code.review.context;

import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.CodeContext;
import com.ai.code.review.contract.DependencyEdgeType;
import com.ai.code.review.contract.RelatedFile;
import com.ai.code.review.contract.SourceWorkspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link RelatedFileResolver}: one-hop exact-import and same-package
 * resolution, ambiguity diagnostics, and related-file bounds.
 */
class RelatedFileResolverTest {

    private final RelatedFileResolver resolver =
            new RelatedFileResolver(new JavaAstAnalyzer(), ReviewLimits.defaults());

    @TempDir
    Path root;

    @Test
    void resolvesExactImport() throws IOException {
        write("module-a/src/main/java/a/Helper.java", "package a;\npublic class Helper {}\n");
        write("module-b/src/main/java/b/Client.java",
                "package b;\nimport a.Helper;\npublic class Client { Helper h; }\n");

        SourceWorkspace workspace = workspace("module-a/src/main/java/a/Helper.java",
                "module-b/src/main/java/b/Client.java");
        ChangedFile client = changed("module-b/src/main/java/b/Client.java",
                "package b;\nimport a.Helper;\npublic class Client { Helper h; }\n");

        RelatedFileResolver.Resolution resolution = resolver.resolve(context(workspace, client), 20);

        assertEquals(1, resolution.relatedFiles().size());
        RelatedFile related = resolution.relatedFiles().get(0);
        assertEquals("module-a/src/main/java/a/Helper.java", related.filePath());
        assertEquals(DependencyEdgeType.IMPORT, related.relation());
        assertEquals("package a;\npublic class Helper {}\n", related.content());

        assertEquals(1, resolution.edges().size());
        assertEquals("module-b/src/main/java/b/Client.java", resolution.edges().iterator().next().source());
        assertEquals("module-a/src/main/java/a/Helper.java", resolution.edges().iterator().next().target());
        assertEquals(DependencyEdgeType.IMPORT, resolution.edges().iterator().next().type());
    }

    @Test
    void resolvesSamePackageSimpleType() throws IOException {
        write("module-a/src/main/java/a/Helper.java", "package a;\npublic class Helper {}\n");
        write("module-a/src/main/java/a/Service.java",
                "package a;\npublic class Service { Helper helper = new Helper(); }\n");

        SourceWorkspace workspace = workspace("module-a/src/main/java/a/Helper.java",
                "module-a/src/main/java/a/Service.java");
        ChangedFile service = changed("module-a/src/main/java/a/Service.java",
                "package a;\npublic class Service { Helper helper = new Helper(); }\n");

        RelatedFileResolver.Resolution resolution = resolver.resolve(context(workspace, service), 20);

        assertEquals(1, resolution.relatedFiles().size());
        assertEquals(DependencyEdgeType.SAME_PACKAGE, resolution.relatedFiles().get(0).relation());
        assertEquals(DependencyEdgeType.SAME_PACKAGE, resolution.edges().iterator().next().type());
    }

    @Test
    void reportsAmbiguousReferenceWithoutInventingNode() throws IOException {
        write("module-a/src/main/java/a/Util.java", "package a;\npublic class Util {}\n");
        write("module-b/src/main/java/a/Util.java", "package a;\npublic class Util {}\n");
        write("module-a/src/main/java/a/Service.java",
                "package a;\npublic class Service { Util util; }\n");

        SourceWorkspace workspace = workspace("module-a/src/main/java/a/Util.java",
                "module-b/src/main/java/a/Util.java",
                "module-a/src/main/java/a/Service.java");
        ChangedFile service = changed("module-a/src/main/java/a/Service.java",
                "package a;\npublic class Service { Util util; }\n");

        RelatedFileResolver.Resolution resolution = resolver.resolve(context(workspace, service), 20);

        assertTrue(resolution.relatedFiles().isEmpty(), "ambiguous reference must not invent a node");
        assertTrue(resolution.edges().isEmpty(), "ambiguous reference must not invent an edge");
        assertTrue(resolution.diagnostics().stream().anyMatch(d -> d.contains("Ambiguous reference 'Util'")),
                "expected an ambiguity diagnostic, got: " + resolution.diagnostics());
    }

    @Test
    void boundsRelatedFiles() throws IOException {
        write("module-a/src/main/java/a/Helper.java", "package a;\npublic class Helper {}\n");
        write("module-a/src/main/java/a/Service.java",
                "package a;\npublic class Service { Helper helper; }\n");

        SourceWorkspace workspace = workspace("module-a/src/main/java/a/Helper.java",
                "module-a/src/main/java/a/Service.java");
        ChangedFile service = changed("module-a/src/main/java/a/Service.java",
                "package a;\npublic class Service { Helper helper; }\n");

        RelatedFileResolver.Resolution resolution = resolver.resolve(context(workspace, service), 0);

        assertTrue(resolution.relatedFiles().isEmpty());
        assertTrue(resolution.diagnostics().stream().anyMatch(d -> d.contains("limit")),
                "expected a limit diagnostic, got: " + resolution.diagnostics());
    }

    @Test
    void reportsZeroHitImport() throws IOException {
        write("a/Service.java",
                "package a;\nimport com.example.Missing;\npublic class Service {}\n");

        SourceWorkspace workspace = workspace("a/Service.java");
        ChangedFile service = changed("a/Service.java",
                "package a;\nimport com.example.Missing;\npublic class Service {}\n");

        RelatedFileResolver.Resolution resolution = resolver.resolve(context(workspace, service), 20);

        assertTrue(resolution.diagnostics().stream().anyMatch(d ->
                        d.contains("com.example.Missing") && d.contains("not resolved from workspace")),
                "expected a zero-hit import diagnostic, got: " + resolution.diagnostics());
    }

    @Test
    void reportsWildcardImport() throws IOException {
        write("a/Service.java",
                "package a;\nimport java.util.*;\npublic class Service { List<String> x; }\n");

        SourceWorkspace workspace = workspace("a/Service.java");
        ChangedFile service = changed("a/Service.java",
                "package a;\nimport java.util.*;\npublic class Service { List<String> x; }\n");

        RelatedFileResolver.Resolution resolution = resolver.resolve(context(workspace, service), 20);

        assertTrue(resolution.diagnostics().stream().anyMatch(d ->
                        d.contains("wildcard import 'java.util.*'")),
                "expected a wildcard import diagnostic, got: " + resolution.diagnostics());
    }

    @Test
    void reportsStaticImport() throws IOException {
        write("a/Service.java",
                "package a;\nimport static java.util.Collections.emptyList;\npublic class Service {}\n");

        SourceWorkspace workspace = workspace("a/Service.java");
        ChangedFile service = changed("a/Service.java",
                "package a;\nimport static java.util.Collections.emptyList;\npublic class Service {}\n");

        RelatedFileResolver.Resolution resolution = resolver.resolve(context(workspace, service), 20);

        assertTrue(resolution.diagnostics().stream().anyMatch(d ->
                        d.contains("static import 'static java.util.Collections.emptyList'")),
                "expected a static import diagnostic, got: " + resolution.diagnostics());
    }

    @Test
    void reportsNestedReference() throws IOException {
        write("a/Service.java",
                "package a;\nimport a.Missing.Inner;\npublic class Service { Inner inner; }\n");

        SourceWorkspace workspace = workspace("a/Service.java");
        ChangedFile service = changed("a/Service.java",
                "package a;\nimport a.Missing.Inner;\npublic class Service { Inner inner; }\n");

        RelatedFileResolver.Resolution resolution = resolver.resolve(context(workspace, service), 20);

        assertTrue(resolution.diagnostics().stream().anyMatch(d ->
                        d.contains("a.Missing.Inner") && d.contains("not resolved from workspace")),
                "expected a nested reference diagnostic, got: " + resolution.diagnostics());
    }

    @Test
    void resolvesNestedReferenceToTopLevelFile() throws IOException {
        write("module-a/src/main/java/a/Outer.java",
                "package a;\npublic class Outer { public static class Inner {} }\n");
        write("module-a/src/main/java/a/Service.java",
                "package a;\npublic class Service { Outer.Inner inner; }\n");

        SourceWorkspace workspace = workspace("module-a/src/main/java/a/Outer.java",
                "module-a/src/main/java/a/Service.java");
        ChangedFile service = changed("module-a/src/main/java/a/Service.java",
                "package a;\npublic class Service { Outer.Inner inner; }\n");

        RelatedFileResolver.Resolution resolution = resolver.resolve(context(workspace, service), 20);

        assertEquals(1, resolution.relatedFiles().size());
        assertEquals("module-a/src/main/java/a/Outer.java", resolution.relatedFiles().get(0).filePath());
        assertEquals(DependencyEdgeType.SAME_PACKAGE, resolution.edges().iterator().next().type());
        assertEquals("module-a/src/main/java/a/Outer.java", resolution.edges().iterator().next().target());
    }

    @Test
    void nestedImportDoesNotResolveSimpleUsageToUnrelatedSamePackageType() throws IOException {
        write("a/Outer.java", "package a;\npublic class Outer { public static class Inner {} }\n");
        write("a/Inner.java", "package a;\npublic class Inner {}\n");
        write("a/Service.java",
                "package a;\nimport a.Outer.Inner;\npublic class Service { Inner inner; }\n");

        SourceWorkspace workspace = workspace("a/Outer.java", "a/Inner.java", "a/Service.java");
        ChangedFile service = changed("a/Service.java",
                "package a;\nimport a.Outer.Inner;\npublic class Service { Inner inner; }\n");

        RelatedFileResolver.Resolution resolution = resolver.resolve(context(workspace, service), 20);

        assertEquals(1, resolution.relatedFiles().size());
        assertEquals("a/Outer.java", resolution.relatedFiles().get(0).filePath());
        assertEquals(DependencyEdgeType.IMPORT, resolution.relatedFiles().get(0).relation());
        assertEquals(1, resolution.edges().size());
        var edge = resolution.edges().iterator().next();
        assertEquals("a/Outer.java", edge.target());
        assertEquals(DependencyEdgeType.IMPORT, edge.type());
        assertFalse(resolution.relatedFiles().stream().anyMatch(r -> r.filePath().equals("a/Inner.java")),
                "must not resolve the simple usage to an unrelated same-package type");
        assertTrue(resolution.diagnostics().stream().noneMatch(d -> d.contains("'Inner'")),
                "no unresolved diagnostic expected for the covered simple usage, got: "
                        + resolution.diagnostics());
    }

    private SourceWorkspace workspace(String... files) {
        return new SourceWorkspace(root, "source-sha", "target-sha",
                com.ai.code.review.contract.BuildSystem.MAVEN, List.of(files));
    }

    private CodeContext context(SourceWorkspace workspace, ChangedFile file) {
        return new CodeContext(
                "repo#1", List.of(file), List.of(), List.of(), List.of(), null,
                workspace, true, List.of());
    }

    private ChangedFile changed(String path, String content) {
        return new ChangedFile(path, path, ChangeType.MODIFIED, 0, 0, "", null, content, false);
    }

    private void write(String relativePath, String content) throws IOException {
        Path file = root.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }
}
