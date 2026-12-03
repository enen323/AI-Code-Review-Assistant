package com.ai.code.review.context;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Tests for {@link MavenProjectDetector} root-pom detection.
 */
class MavenProjectDetectorTest {

    private final MavenProjectDetector detector = new MavenProjectDetector();

    @TempDir
    Path workspace;

    @Test
    void detectsRootPomInWorkspaceRoot() throws Exception {
        Files.writeString(workspace.resolve("pom.xml"), "<project/>");

        assertEquals(workspace, detector.detectMavenRoot(workspace));
    }

    @Test
    void detectsSingleNestedDirectory() throws Exception {
        Path project = Files.createDirectory(workspace.resolve("proj"));
        Files.writeString(project.resolve("pom.xml"), "<project/>");
        Files.createDirectories(project.resolve("src"));

        assertEquals(project, detector.detectMavenRoot(workspace));
    }

    @Test
    void detectsMultiModuleAggregator() throws Exception {
        Path parent = Files.createDirectory(workspace.resolve("parent"));
        Files.writeString(parent.resolve("pom.xml"), "<project/>");
        Path moduleA = Files.createDirectories(parent.resolve("module-a"));
        Files.writeString(moduleA.resolve("pom.xml"), "<project/>");
        Path moduleB = Files.createDirectories(parent.resolve("module-b"));
        Files.writeString(moduleB.resolve("pom.xml"), "<project/>");

        assertEquals(parent, detector.detectMavenRoot(workspace));
    }

    @Test
    void returnsNullWhenNoPom() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/Foo.java"), "class Foo {}");

        assertNull(detector.detectMavenRoot(workspace));
    }
}
