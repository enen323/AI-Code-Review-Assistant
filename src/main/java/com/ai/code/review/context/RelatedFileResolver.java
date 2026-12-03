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
import java.util.Arrays;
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
 * An exact import or type usage produces an edge and a related file only when
 * exactly one workspace file declares the referenced package + top-level type.
 * Nested references ({@code Outer.Inner}) and nested imports map to the file
 * declaring the top-level {@code Outer}. A name declared by more than one
 * workspace file is ambiguous and yields a diagnostic without a node or edge.
 * Wildcard imports, static imports, and unresolved imports (including external
 * JDK/third-party imports) each yield a diagnostic naming the source file and
 * the raw symbol.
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

        // shortcut: diagnostics are unbounded for now; cap per-reference reporting later if needed.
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

            // (a) imports: static/wildcard are reported, exact/nested are resolved
            for (String imp : summary.imports()) {
                if (imp.isBlank()) {
                    continue;
                }
                if (imp.startsWith("static ")) {
                    diagnostics.add("static import '" + imp + "' in " + sourcePath
                            + " not resolved (static imports are not resolved)");
                    continue;
                }
                if (imp.endsWith(".*")) {
                    diagnostics.add("wildcard import '" + imp + "' in " + sourcePath
                            + " not resolved (wildcard imports are not resolved)");
                    continue;
                }
                ImportRef ref = parseImport(imp);
                coveredByImport.add(ref.topLevelType);
                coveredByImport.add(finalSegment(imp));
                resolveReference(sourcePath, ref.packageName, ref.topLevelType,
                        DependencyEdgeType.IMPORT, imp, typeIndex, workspace,
                        related, edges, diagnostics, maxFiles, true);
            }

            // (b) same-package type usages (simple and qualified/nested)
            for (String name : astAnalyzer.usedTypeNames(unit)) {
                String topLevel = topLevelSegment(name);
                if (coveredByImport.contains(topLevel) || declaredTypes.contains(topLevel)) {
                    continue;
                }
                resolveReference(sourcePath, pkg, topLevel, DependencyEdgeType.SAME_PACKAGE,
                        name, typeIndex, workspace, related, edges, diagnostics, maxFiles, false);
            }
        }

        return new Resolution(related, List.copyOf(edges), diagnostics);
    }

    private void resolveReference(String sourcePath, String targetPkg, String topLevelType,
                                  DependencyEdgeType relation, String rawSymbol,
                                  Map<String, List<String>> typeIndex, SourceWorkspace workspace,
                                  List<RelatedFile> related, Set<DependencyEdge> edges,
                                  List<String> diagnostics, int maxFiles, boolean reportUnresolved) {
        List<String> hits = typeIndex.getOrDefault(key(targetPkg, topLevelType), List.of());
        if (hits.size() == 1) {
            String target = hits.get(0);
            if (target.equals(sourcePath)) {
                return; // never self-reference
            }
            boolean alreadyAdded = related.stream().anyMatch(r -> r.filePath().equals(target));
            if (alreadyAdded) {
                return; // dedupe before the max-files limit so an already-resolved file is not a "limit reached"
            }
            if (related.size() >= maxFiles) {
                diagnostics.add("Related file limit (" + maxFiles + ") reached while resolving '"
                        + rawSymbol + "' in " + sourcePath);
                return;
            }
            edges.add(new DependencyEdge(sourcePath, target, relation));
            related.add(readRelated(target, workspace, relation));
        } else if (hits.size() > 1) {
            diagnostics.add("Ambiguous reference '" + rawSymbol + "' in " + sourcePath
                    + " resolves to multiple workspace files: " + hits);
        } else if (reportUnresolved) {
            diagnostics.add("Reference '" + rawSymbol + "' in " + sourcePath
                    + " not resolved from workspace");
        }
        // Unresolved type usages (e.g. String, java.util.List) are external and stay silent.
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

    /**
     * Splits an import into its package and top-level type. The first segment
     * starting with an uppercase letter is treated as the top-level type (the Java
     * convention); a fully lower-case import falls back to the last segment.
     */
    private static ImportRef parseImport(String imp) {
        String[] parts = imp.split("\\.");
        for (int i = 0; i < parts.length; i++) {
            if (!parts[i].isEmpty() && Character.isUpperCase(parts[i].charAt(0))) {
                return new ImportRef(String.join(".", Arrays.copyOfRange(parts, 0, i)), parts[i]);
            }
        }
        return new ImportRef(
                String.join(".", Arrays.copyOfRange(parts, 0, parts.length - 1)),
                parts[parts.length - 1]);
    }

    private static String topLevelSegment(String name) {
        int dot = name.indexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String finalSegment(String qualified) {
        int dot = qualified.lastIndexOf('.');
        return dot >= 0 ? qualified.substring(dot + 1) : qualified;
    }

    private static String key(String pkg, String type) {
        return pkg + "#" + type;
    }

    private record ImportRef(String packageName, String topLevelType) {}

    /**
     * Result of reference resolution: related files, their dependency edges, and
     * diagnostics for unresolved, ambiguous, wildcard, static, or limit-hit references.
     */
    public record Resolution(
            List<RelatedFile> relatedFiles,
            List<DependencyEdge> edges,
            List<String> diagnostics
    ) {}
}
