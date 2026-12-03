package com.ai.code.review.context;

import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.CodeContext;
import com.ai.code.review.contract.DependencyEdge;
import com.ai.code.review.contract.DependencyEdgeType;
import com.ai.code.review.contract.RelatedFile;
import com.ai.code.review.contract.SourceWorkspace;
import com.github.javaparser.ast.CompilationUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Resolves one-hop references from changed Java files to other workspace files.
 *
 * Resolution never guesses: an exact import or same-package simple type reference
 * produces an edge and a related file only when exactly one workspace file
 * declares the referenced package + top-level type. A name declared by more than
 * one workspace file is ambiguous and yields a diagnostic without a node or edge.
 * Wildcard imports, static imports, and nested-type references are not resolved.
 * External references (JDK/third-party) that have no workspace declaration are
 * simply ignored.
 */
public class RelatedFileResolver {

    private static final Logger log = LoggerFactory.getLogger(RelatedFileResolver.class);

    private final JavaAstAnalyzer astAnalyzer;
    private final ReviewLimits limits;

    public RelatedFileResolver(JavaAstAnalyzer astAnalyzer, ReviewLimits limits) {
        this.astAnalyzer = astAnalyzer;
        this.limits = limits;
    }

    /**
     * @param context  analysis context carrying changed files and the workspace
     * @param maxFiles maximum number of related files to return
     * @return resolved related files, their edges, and resolution diagnostics
     */
    public Resolution resolve(CodeContext context, int maxFiles) {
        if (context == null || context.sourceWorkspace() == null || context.changedFiles() == null) {
            return new Resolution(List.of(), List.of(), List.of());
        }
        SourceWorkspace workspace = context.sourceWorkspace();
        Map<String, List<String>> typeIndex = buildTypeIndex(workspace);

        List<RelatedFile> related = new ArrayList<>();
        Set<DependencyEdge> edges = new LinkedHashSet<>();
        List<String> diagnostics = new ArrayList<>();

        for (ChangedFile file : context.changedFiles()) {
            String sourcePath = sourcePath(file);
            if (sourcePath == null || !sourcePath.endsWith(".java")) {
                continue;
            }
            String content = content(file);
            if (content == null) {
                continue;
            }
            Optional<CompilationUnit> parsed = astAnalyzer.parse(content);
            if (parsed.isEmpty()) {
                continue; // AST failure is already recorded by ContextBuilder
            }
            CompilationUnit unit = parsed.get();
            JavaAstSummary summary = astAnalyzer.summarize(unit);
            String pkg = summary.packageName() == null ? "" : summary.packageName();
            Set<String> declaredTypes = new HashSet<>(summary.topLevelTypes());
            declaredTypes.addAll(summary.nestedTypes());
            Set<String> coveredByImport = new HashSet<>();

            // (a) exact imports
            for (String imp : summary.imports()) {
                if (imp.startsWith("static ") || imp.endsWith(".*")) {
                    continue; // static/wildcard imports are not resolved
                }
                int dot = imp.lastIndexOf('.');
                if (dot <= 0) {
                    continue; // default-package or malformed import
                }
                String targetPkg = imp.substring(0, dot);
                String type = imp.substring(dot + 1);
                if (type.isBlank() || type.contains(".")) {
                    continue; // nested-type reference is not resolved
                }
                coveredByImport.add(type);
                resolveTarget(sourcePath, targetPkg, type, DependencyEdgeType.IMPORT,
                        typeIndex, workspace, related, edges, diagnostics, maxFiles);
            }

            // (b) same-package simple type usages
            for (String name : astAnalyzer.usedSimpleTypes(unit)) {
                if (coveredByImport.contains(name) || declaredTypes.contains(name)) {
                    continue;
                }
                resolveTarget(sourcePath, pkg, name, DependencyEdgeType.SAME_PACKAGE,
                        typeIndex, workspace, related, edges, diagnostics, maxFiles);
            }
        }

        return new Resolution(related, List.copyOf(edges), diagnostics);
    }

    private void resolveTarget(String sourcePath, String targetPkg, String type,
                               DependencyEdgeType relation, Map<String, List<String>> typeIndex,
                               SourceWorkspace workspace, List<RelatedFile> related,
                               Set<DependencyEdge> edges, List<String> diagnostics, int maxFiles) {
        List<String> hits = typeIndex.getOrDefault(key(targetPkg, type), List.of());
        if (hits.size() == 1) {
            String target = hits.get(0);
            if (target.equals(sourcePath)) {
                return; // never self-reference
            }
            if (related.size() >= maxFiles) {
                diagnostics.add("Related file limit (" + maxFiles + ") reached while resolving '"
                        + type + "' in " + sourcePath);
                return;
            }
            edges.add(new DependencyEdge(sourcePath, target, relation));
            boolean alreadyAdded = related.stream().anyMatch(r -> r.filePath().equals(target));
            if (!alreadyAdded) {
                related.add(readRelated(target, workspace, relation));
            }
        } else if (hits.size() > 1) {
            diagnostics.add("Ambiguous reference '" + type + "' in " + sourcePath
                    + " resolves to multiple workspace files: " + hits);
        }
        // zero hits -> external dependency, not a workspace reference
    }

    private Map<String, List<String>> buildTypeIndex(SourceWorkspace workspace) {
        Map<String, List<String>> index = new HashMap<>();
        for (String repoPath : workspace.files()) {
            if (!repoPath.endsWith(".java")) {
                continue;
            }
            Optional<JavaAstSummary> summary = astAnalyzer.analyze(workspace.rootPath().resolve(repoPath));
            if (summary.isEmpty()) {
                continue;
            }
            String pkg = summary.get().packageName() == null ? "" : summary.get().packageName();
            for (String type : summary.get().topLevelTypes()) {
                index.computeIfAbsent(key(pkg, type), k -> new ArrayList<>()).add(repoPath);
            }
        }
        return index;
    }

    private RelatedFile readRelated(String repoPath, SourceWorkspace workspace,
                                    DependencyEdgeType relation) {
        Path file = workspace.rootPath().resolve(repoPath);
        String content = null;
        boolean truncated = false;
        try {
            if (Files.isRegularFile(file)) {
                byte[] bytes = Files.readAllBytes(file);
                int limit = (int) Math.min(limits.maxFileBytes(), (long) Integer.MAX_VALUE);
                if (bytes.length > limit) {
                    // shortcut: byte-slicing may split a multi-byte UTF-8 char at the boundary,
                    // acceptable for review context; upgrade to line-safe slicing if needed.
                    content = new String(bytes, 0, limit, StandardCharsets.UTF_8);
                    truncated = true;
                } else {
                    content = new String(bytes, StandardCharsets.UTF_8);
                }
            }
        } catch (IOException e) {
            log.warn("Failed to read related file {}: {}", repoPath, e.getMessage());
        }
        return new RelatedFile(repoPath, relation, content, truncated);
    }

    private String sourcePath(ChangedFile file) {
        return file.changeType() == ChangeType.DELETED ? file.oldPath() : file.newPath();
    }

    private String content(ChangedFile file) {
        return file.changeType() == ChangeType.DELETED ? file.oldContent() : file.newContent();
    }

    private static String key(String pkg, String type) {
        return pkg + "#" + type;
    }

    /**
     * Result of reference resolution: related files, their dependency edges, and
     * diagnostics for ambiguous or limit-hit references.
     */
    public record Resolution(
            List<RelatedFile> relatedFiles,
            List<DependencyEdge> edges,
            List<String> diagnostics
    ) {}
}
