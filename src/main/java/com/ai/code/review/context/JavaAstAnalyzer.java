package com.ai.code.review.context;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Parses Java sources with JavaParser and reduces them to a {@link JavaAstSummary}.
 *
 * Parse failures return {@link Optional#empty()}; the caller records a diagnostic.
 * AST failure never fabricates a summary, so real text context is preserved upstream.
 */
public class JavaAstAnalyzer {

    private static final Logger log = LoggerFactory.getLogger(JavaAstAnalyzer.class);

    private static final JavaParser PARSER = new JavaParser(
            new ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21));

    /**
     * Parses a Java file on disk.
     *
     * @param javaFile path to a {@code .java} file
     * @return the summary, or empty when the file is unreadable or does not parse
     */
    public Optional<JavaAstSummary> analyze(Path javaFile) {
        if (javaFile == null) {
            return Optional.empty();
        }
        try {
            return analyze(Files.readString(javaFile, StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.warn("Failed to read Java file {}: {}", javaFile, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Parses in-memory Java source.
     */
    Optional<JavaAstSummary> analyze(String source) {
        return parse(source).map(this::summarize);
    }

    /**
     * Parses in-memory Java source into a compilation unit, returning empty on any
     * parse or recovery failure.
     */
    Optional<CompilationUnit> parse(String source) {
        if (source == null || source.isBlank()) {
            return Optional.empty();
        }
        try {
            ParseResult<CompilationUnit> result = PARSER.parse(source);
            if (!result.isSuccessful() || result.getResult().isEmpty()) {
                return Optional.empty();
            }
            return result.getResult();
        } catch (RuntimeException e) {
            log.warn("Java parse failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Collects simple type names used as {@code ClassOrInterfaceType} references
     * (fields, locals, parameters, return types, {@code new} expressions, generic
     * arguments). Qualified names are ignored so only same-package simple names
     * remain as resolution candidates.
     */
    Set<String> usedSimpleTypes(CompilationUnit unit) {
        Set<String> names = new LinkedHashSet<>();
        for (ClassOrInterfaceType type : unit.findAll(ClassOrInterfaceType.class)) {
            String name = type.getNameAsString();
            if (name != null && !name.isBlank() && !name.contains(".")) {
                names.add(name);
            }
        }
        return names;
    }

    JavaAstSummary summarize(CompilationUnit unit) {
        String packageName = unit.getPackageDeclaration()
                .map(pd -> pd.getNameAsString())
                .orElse(null);

        List<String> imports = new ArrayList<>();
        for (ImportDeclaration declaration : unit.getImports()) {
            imports.add(importString(declaration));
        }

        List<String> topLevelTypes = unit.getTypes().stream()
                .map(type -> type.getNameAsString())
                .toList();

        List<String> nestedTypes = new ArrayList<>();
        for (TypeDeclaration<?> type : unit.findAll(TypeDeclaration.class)) {
            if (!(type.getParentNode().orElse(null) instanceof CompilationUnit)) {
                nestedTypes.add(type.getNameAsString());
            }
        }

        List<String> methodSignatures = unit.findAll(MethodDeclaration.class).stream()
                .map(MethodDeclaration::getDeclarationAsString)
                .toList();

        return new JavaAstSummary(packageName, imports, topLevelTypes, nestedTypes, methodSignatures);
    }

    private String importString(ImportDeclaration declaration) {
        StringBuilder sb = new StringBuilder();
        if (declaration.isStatic()) {
            sb.append("static ");
        }
        sb.append(declaration.getNameAsString());
        if (declaration.isAsterisk()) {
            sb.append(".*");
        }
        return sb.toString();
    }
}
