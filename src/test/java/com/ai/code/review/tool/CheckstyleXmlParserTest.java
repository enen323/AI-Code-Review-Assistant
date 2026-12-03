package com.ai.code.review.tool;

import com.ai.code.review.contract.BuildSystem;
import com.ai.code.review.contract.ReviewSeverity;
import com.ai.code.review.contract.SourceWorkspace;
import com.ai.code.review.contract.ToolFinding;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link CheckstyleXmlParser}: real Checkstyle XML in, normalized
 * {@link ToolFinding}s out, plus explicit failure on unusable reports.
 */
class CheckstyleXmlParserTest {

    private final CheckstyleXmlParser parser = new CheckstyleXmlParser();

    @TempDir
    Path workspaceRoot;

    @Test
    void parsesErrorsIntoNormalizedFindings() throws Exception {
        Path report = writeReport("""
                <?xml version="1.0" encoding="UTF-8"?>
                <checkstyle version="10.20.1">
                  <file name="/workspace/src/main/java/com/example/Foo.java">
                    <error line="7" column="5" severity="warning"
                           message="Member name 'bar' must match pattern."
                           source="com.puppycrawl.tools.checkstyle.checks.naming.MemberNameCheck"/>
                    <error line="9" column="1" severity="error"
                           message="Line is longer than 100 characters."
                           source="com.puppycrawl.tools.checkstyle.checks.sizes.LineLengthCheck"/>
                  </file>
                </checkstyle>
                """);

        List<ToolFinding> findings = parser.parse(report, workspace(
                List.of("pom.xml", "src/main/java/com/example/Foo.java")));

        assertEquals(2, findings.size());
        ToolFinding first = findings.get(0);
        assertEquals("checkstyle", first.tool());
        assertEquals("com.puppycrawl.tools.checkstyle.checks.naming.MemberNameCheck", first.ruleId());
        assertEquals(ReviewSeverity.MINOR, first.severity());
        assertEquals("STYLE", first.category());
        assertEquals("src/main/java/com/example/Foo.java", first.filePath());
        assertEquals(7, first.lineStart());
        assertEquals(7, first.lineEnd());
        assertEquals("Member name 'bar' must match pattern.", first.message());
        assertEquals(ReviewSeverity.MAJOR, findings.get(1).severity());
    }

    @Test
    void producesFileLevelFindingWhenLineIsMissing() throws Exception {
        Path report = writeReport("""
                <?xml version="1.0" encoding="UTF-8"?>
                <checkstyle version="10.20.1">
                  <file name="/workspace/src/main/java/com/example/Bar.java">
                    <error severity="info" message="File does not end with a newline."
                           source="com.puppycrawl.tools.checkstyle.checks.NewlineAtEndOfFileCheck"/>
                  </file>
                </checkstyle>
                """);

        List<ToolFinding> findings = parser.parse(report, workspace(
                List.of("pom.xml", "src/main/java/com/example/Bar.java")));

        assertEquals(1, findings.size());
        assertEquals("src/main/java/com/example/Bar.java", findings.get(0).filePath());
        assertEquals(0, findings.get(0).lineStart());
        assertEquals(0, findings.get(0).lineEnd());
        assertEquals(ReviewSeverity.INFO, findings.get(0).severity());
    }

    @Test
    void mapsAbsoluteWorkspacePathToMultiModuleRepositoryPath() throws Exception {
        Path report = writeReport("""
                <?xml version="1.0" encoding="UTF-8"?>
                <checkstyle version="10.20.1">
                  <file name="/workspace/module-a/src/main/java/a/Svc.java">
                    <error line="3" severity="warning" message="Missing a Javadoc comment."
                           source="com.puppycrawl.tools.checkstyle.checks.javadoc.MissingJavadocMethodCheck"/>
                  </file>
                </checkstyle>
                """);

        List<ToolFinding> findings = parser.parse(report, workspace(List.of(
                "pom.xml",
                "module-a/src/main/java/a/Svc.java",
                "module-b/src/main/java/b/Other.java")));

        assertEquals("module-a/src/main/java/a/Svc.java", findings.get(0).filePath());
    }

    @Test
    void throwsWhenReportFileIsMissing() {
        ToolOutputException error = assertThrows(ToolOutputException.class,
                () -> parser.parse(workspaceRoot.resolve("absent.xml"), workspace(List.of("pom.xml"))));

        assertTrue(error.getMessage().contains("absent.xml"), error.getMessage());
    }

    @Test
    void throwsOnMalformedXml() throws Exception {
        Path report = writeReport("""
                <?xml version="1.0" encoding="UTF-8"?>
                <checkstyle version="10.20.1">
                  <file name="/workspace/Broken.java">
                """);

        ToolOutputException error = assertThrows(ToolOutputException.class,
                () -> parser.parse(report, workspace(List.of("pom.xml"))));

        assertTrue(error.getMessage().contains("report.xml"), error.getMessage());
    }

    private Path writeReport(String xml) throws Exception {
        Path report = workspaceRoot.resolve("report.xml");
        Files.writeString(report, xml);
        return report;
    }

    private SourceWorkspace workspace(List<String> files) {
        return new SourceWorkspace(workspaceRoot, "source-sha", "target-sha", BuildSystem.MAVEN, files);
    }
}
