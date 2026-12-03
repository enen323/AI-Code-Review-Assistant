package com.ai.code.review.context;

import java.util.List;

/**
 * Structural summary of a single Java source file.
 *
 * {@code packageName} is {@code null} for the default package. Imports are raw
 * strings without the {@code import} keyword or trailing semicolon: a static
 * import keeps a leading {@code "static "} marker and a wildcard import keeps a
 * trailing {@code ".*"}, e.g. {@code "a.b.C"}, {@code "a.b.*"},
 * {@code "static a.b.C.method"}.
 */
public record JavaAstSummary(
        String packageName,
        List<String> imports,
        List<String> topLevelTypes,
        List<String> nestedTypes,
        List<String> methodSignatures
) {}
