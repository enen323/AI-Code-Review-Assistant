package com.ai.code.review.context;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * Locates the Maven project root inside an extracted source workspace.
 */
public class MavenProjectDetector {

    /**
     * Returns the directory holding the root {@code pom.xml}, or {@code null} when
     * no {@code pom.xml} exists anywhere in the workspace. For multi-module
     * projects the shallowest {@code pom.xml} (the parent aggregator) wins.
     */
    public Path detectMavenRoot(Path workspaceRoot) {
        if (workspaceRoot == null || !Files.isDirectory(workspaceRoot)) {
            return null;
        }
        if (Files.isRegularFile(workspaceRoot.resolve("pom.xml"))) {
            return workspaceRoot;
        }

        Path best = null;
        int bestDepth = Integer.MAX_VALUE;
        try (Stream<Path> paths = Files.walk(workspaceRoot)) {
            for (Path path : paths.toList()) {
                if (!Files.isRegularFile(path) || !"pom.xml".equals(path.getFileName().toString())) {
                    continue;
                }
                int depth = workspaceRoot.relativize(path).getNameCount();
                if (depth < bestDepth) {
                    bestDepth = depth;
                    best = path.getParent();
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to scan workspace for pom.xml: " + e.getMessage(), e);
        }
        return best;
    }
}
