package com.ai.code.review.context;

import com.ai.code.review.contract.BuildSystem;
import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.CodeContext;
import com.ai.code.review.contract.ContextWindow;
import com.ai.code.review.contract.DependencyEdge;
import com.ai.code.review.contract.DependencyGraph;
import com.ai.code.review.contract.DiffBlock;
import com.ai.code.review.contract.RelatedFile;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ScmClient;
import com.ai.code.review.contract.SourceWorkspace;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Builds a real {@link CodeContext} for a review task: isolated source workspace,
 * changed-file contents, parsed diff blocks, context windows, Java AST summaries,
 * one-hop related files, and a bounded dependency graph.
 *
 * {@code astSupported} is true only when at least one changed {@code .java} file
 * parses successfully. AST parse failures, non-Maven workspaces, ambiguous
 * references, and limit hits are recorded as diagnostics; real text context is
 * preserved even when a step fails.
 */
public class ContextBuilder {

    private static final Logger log = LoggerFactory.getLogger(ContextBuilder.class);

    private final GitDiffParser diffParser;
    private final ScmClient scmClient;
    private final SourceWorkspaceService workspaceService;
    private final ReviewLimits limits;
    private final ContextWindowBuilder windowBuilder;
    private final JavaAstAnalyzer astAnalyzer;
    private final RelatedFileResolver resolver;

    public ContextBuilder(GitDiffParser diffParser, ScmClient scmClient,
                          SourceWorkspaceService workspaceService, ReviewLimits limits,
                          ContextWindowBuilder windowBuilder, JavaAstAnalyzer astAnalyzer,
                          RelatedFileResolver resolver) {
        this.diffParser = diffParser;
        this.scmClient = scmClient;
        this.workspaceService = workspaceService;
        this.limits = limits;
        this.windowBuilder = windowBuilder;
        this.astAnalyzer = astAnalyzer;
        this.resolver = resolver;
    }

    public CodeContext build(ReviewTask task) {
        List<String> diagnostics = new ArrayList<>();
        List<ChangedFile> changedFiles = fetchChangedFiles(task, diagnostics);

        SourceWorkspace workspace = null;
        List<ChangedFile> effective = changedFiles;
        if (!changedFiles.isEmpty()) {
            try {
                workspace = workspaceService.createWorkspace(task);
                effective = workspaceService.enrichChangedFiles(task, workspace, changedFiles);
                if (workspace.buildSystem() != BuildSystem.MAVEN) {
                    diagnostics.add("Workspace is not a Maven project; text context retained");
                }
            } catch (RuntimeException e) {
                log.warn("Failed to build source workspace for task {}: {}", task.prId(), e.getMessage());
                diagnostics.add("Failed to build source workspace: " + e.getMessage());
                if (workspace != null) {
                    workspaceService.cleanup(workspace);
                }
                workspace = null;
                effective = changedFiles;
            }
        }

        for (ChangedFile file : effective) {
            if (file.truncated()) {
                diagnostics.add("content truncated for " + path(file));
            }
        }

        try {
            return assembleContext(task, effective, workspace, diagnostics);
        } catch (RuntimeException | Error e) {
            // The service only receives a workspace on success, so clean up here.
            workspaceService.cleanup(workspace);
            throw e;
        }
    }

    private CodeContext assembleContext(ReviewTask task, List<ChangedFile> effective,
                                        SourceWorkspace workspace, List<String> diagnostics) {
        List<DiffBlock> diffBlocks = new ArrayList<>();
        for (ChangedFile file : effective) {
            diffBlocks.addAll(diffParser.parseDiff(path(file), file.diffContent()));
        }

        List<ContextWindow> windows = new ArrayList<>();
        for (ChangedFile file : effective) {
            windows.addAll(windowBuilder.buildWindows(
                    file, limits.contextLinesBefore(), limits.contextLinesAfter()));
        }

        boolean astSupported = runAst(effective, diagnostics);

        CodeContext analysisContext = new CodeContext(
                task.prId(), effective, diffBlocks, windows,
                List.of(), null, workspace, astSupported, diagnostics);

        RelatedFileResolver.Resolution resolution =
                resolver.resolve(analysisContext, limits.maxRelatedFiles());
        diagnostics.addAll(resolution.diagnostics());

        DependencyGraph graph = buildGraph(effective, resolution.relatedFiles(),
                resolution.edges(), diagnostics);

        return new CodeContext(
                task.prId(),
                effective,
                diffBlocks,
                windows,
                resolution.relatedFiles(),
                graph,
                workspace,
                astSupported,
                List.copyOf(diagnostics));
    }

    private List<ChangedFile> fetchChangedFiles(ReviewTask task, List<String> diagnostics) {
        try {
            List<ChangedFile> files = scmClient.getMergeRequestFiles(
                    task.repositoryId(), task.mergeRequestId(), task.sourceSha(), task.targetSha());
            return files != null ? files : List.of();
        } catch (Exception e) {
            log.warn("Failed to fetch changed files for task {}: {}", task.prId(), e.getMessage());
            diagnostics.add("Failed to fetch changed files: " + e.getMessage());
            return List.of();
        }
    }

    private boolean runAst(List<ChangedFile> files, List<String> diagnostics) {
        boolean anyParsed = false;
        for (ChangedFile file : files) {
            if (!path(file).endsWith(".java")) {
                continue;
            }
            String content = file.changeType() == ChangeType.DELETED
                    ? file.oldContent() : file.newContent();
            if (content == null) {
                continue;
            }
            Optional<JavaAstSummary> summary = astAnalyzer.analyze(content);
            if (summary.isPresent()) {
                anyParsed = true;
            } else {
                diagnostics.add("AST parse failed for " + path(file));
            }
        }
        return anyParsed;
    }

    private DependencyGraph buildGraph(List<ChangedFile> files, List<RelatedFile> relatedFiles,
                                       List<DependencyEdge> edges, List<String> diagnostics) {
        LinkedHashSet<String> nodes = new LinkedHashSet<>();
        for (ChangedFile file : files) {
            nodes.add(path(file));
        }
        for (RelatedFile related : relatedFiles) {
            nodes.add(related.filePath());
        }

        LinkedHashSet<DependencyEdge> boundedEdges = new LinkedHashSet<>();
        for (DependencyEdge edge : edges) {
            if (boundedEdges.size() >= limits.maxGraphEdges()) {
                diagnostics.add("Dependency graph edge limit (" + limits.maxGraphEdges() + ") reached");
                break;
            }
            boundedEdges.add(edge);
        }

        LinkedHashSet<String> boundedNodes = new LinkedHashSet<>();
        for (String node : nodes) {
            if (boundedNodes.size() >= limits.maxGraphNodes()) {
                diagnostics.add("Dependency graph node limit (" + limits.maxGraphNodes() + ") reached");
                break;
            }
            boundedNodes.add(node);
        }

        // Drop edges whose endpoint did not survive the node bound.
        LinkedHashSet<DependencyEdge> survivingEdges = new LinkedHashSet<>();
        for (DependencyEdge edge : boundedEdges) {
            if (boundedNodes.contains(edge.source()) && boundedNodes.contains(edge.target())) {
                survivingEdges.add(edge);
            }
        }

        return new DependencyGraph(Set.copyOf(boundedNodes), Set.copyOf(survivingEdges));
    }

    private String path(ChangedFile file) {
        return file.changeType() == ChangeType.DELETED ? file.oldPath() : file.newPath();
    }
}
