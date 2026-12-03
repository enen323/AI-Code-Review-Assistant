package com.ai.code.review.tool;

import com.ai.code.review.contract.SourceWorkspace;

import java.nio.file.Path;
import java.util.List;

/**
 * Maps paths reported by sandboxed tools (container-absolute, package-relative,
 * or workspace-relative) back to repository-relative paths from the workspace
 * manifest, so multi-module findings carry the right module prefix.
 */
final class RepositoryPaths {

    static final String CONTAINER_WORKSPACE = "/workspace";

    private RepositoryPaths() {
    }

    static String toRepositoryPath(String rawPath, SourceWorkspace workspace) {
        String path = stripKnownPrefixes(rawPath, workspace);
        if (path.isEmpty()) {
            return "";
        }
        List<String> files = workspace.files() == null ? List.of() : workspace.files();
        if (files.contains(path)) {
            return path;
        }
        // Tools report paths relative to a module/compile root; resolve the unique manifest suffix.
        return files.stream()
                .filter(file -> file.endsWith("/" + path))
                .sorted()
                .findFirst()
                .orElse(path);
    }

    private static String stripKnownPrefixes(String rawPath, SourceWorkspace workspace) {
        if (rawPath == null) {
            return "";
        }
        String path = rawPath.trim().replace('\\', '/');
        if (path.startsWith(CONTAINER_WORKSPACE + "/")) {
            path = path.substring(CONTAINER_WORKSPACE.length() + 1);
        } else if (path.equals(CONTAINER_WORKSPACE)) {
            path = "";
        }
        Path root = workspace.rootPath();
        if (root != null) {
            String rootPath = root.toAbsolutePath().normalize().toString().replace('\\', '/');
            if (path.startsWith(rootPath + "/")) {
                path = path.substring(rootPath.length() + 1);
            }
        }
        while (path.startsWith("/") || path.startsWith("./")) {
            path = path.startsWith("/") ? path.substring(1) : path.substring(2);
        }
        return path;
    }
}
