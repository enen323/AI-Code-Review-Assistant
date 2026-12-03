package com.ai.code.review.context;

import com.github.javaparser.ast.CompilationUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link JavaAstAnalyzer}: structural summary extraction and the
 * empty-on-failure contract (parse failures never fabricate a summary).
 */
class JavaAstAnalyzerTest {

    private final JavaAstAnalyzer analyzer = new JavaAstAnalyzer();

    @TempDir
    Path tempDir;

    @Test
    void extractsPackageImportsTypesAndMethods() throws IOException {
        Path file = write("Service.java", """
                package com.example;

                import java.util.List;
                import java.util.*;
                import static java.util.Collections.emptyList;

                public class Service {
                    private final List<String> values = emptyList();

                    public String run(int id) {
                        return values.get(id);
                    }

                    static class Inner {
                        void ping() {
                        }
                    }
                }
                """);

        Optional<JavaAstSummary> summary = analyzer.analyze(file);

        assertTrue(summary.isPresent());
        assertEquals("com.example", summary.get().packageName());
        assertEquals(List.of("java.util.List", "java.util.*", "static java.util.Collections.emptyList"),
                summary.get().imports());
        assertEquals(List.of("Service"), summary.get().topLevelTypes());
        assertEquals(List.of("Inner"), summary.get().nestedTypes());
        assertTrue(summary.get().methodSignatures().stream()
                .anyMatch(m -> m.contains("run") && m.contains("int id")));
    }

    @Test
    void returnsEmptyOnParseFailure() throws IOException {
        Path file = write("Broken.java", "this is not valid java {{{");

        assertTrue(analyzer.analyze(file).isEmpty());
    }

    @Test
    void returnsEmptyForMissingFile() {
        assertTrue(analyzer.analyze(tempDir.resolve("nope.java")).isEmpty());
    }

    @Test
    void collectsUsedTypeNames() throws IOException {
        Path file = write("Uses.java", """
                package a;

                public class Uses {
                    private final Helper helper = new Helper();
                    private final java.util.List<String> list;
                }
                """);

        Optional<CompilationUnit> unit = analyzer.parse(Files.readString(file));
        assertTrue(unit.isPresent());

        Set<String> used = analyzer.usedTypeNames(unit.get());
        assertTrue(used.contains("Helper"), "simple Helper type usage should be collected");
        assertTrue(used.contains("java.util.List"), "qualified type names should be collected");
    }

    private Path write(String name, String content) throws IOException {
        Path file = tempDir.resolve(name);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }
}
