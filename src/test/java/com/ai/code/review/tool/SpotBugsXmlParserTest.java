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
 * Tests for {@link SpotBugsXmlParser}: real SpotBugs XML in, normalized
 * {@link ToolFinding}s out, plus explicit failure on unusable reports.
 */
class SpotBugsXmlParserTest {

    private final SpotBugsXmlParser parser = new SpotBugsXmlParser();

    @TempDir
    Path workspaceRoot;

    @Test
    void parsesBugInstanceIntoNormalizedFinding() throws Exception {
        Path report = writeReport("""
                <?xml version="1.0" encoding="UTF-8"?>
                <BugCollection version="4.8.6" sequence="0" timestamp="0">
                  <BugInstance type="DM_DEFAULT_ENCODING" priority="2" rank="9">
                    <ShortMessage>Found reliance on default encoding</ShortMessage>
                    <LongMessage>Found reliance on default encoding in com.example.Foo.read()</LongMessage>
                    <Class classname="com.example.Foo">
                      <SourceLine classname="com.example.Foo" start="10" end="12"
                                  sourcefile="Foo.java" sourcepath="com/example/Foo.java"/>
                    </Class>
                    <SourceLine classname="com.example.Foo" primary="true" start="10" end="12"
                                sourcefile="Foo.java" sourcepath="com/example/Foo.java"/>
                  </BugInstance>
                </BugCollection>
                """);

        List<ToolFinding> findings = parser.parse(report, workspace(
                List.of("pom.xml", "src/main/java/com/example/Foo.java")));

        assertEquals(1, findings.size());
        ToolFinding finding = findings.get(0);
        assertEquals("spotbugs", finding.tool());
        assertEquals("DM_DEFAULT_ENCODING", finding.ruleId());
        assertEquals(ReviewSeverity.MAJOR, finding.severity());
        assertEquals("SECURITY", finding.category());
        assertEquals("src/main/java/com/example/Foo.java", finding.filePath());
        assertEquals(10, finding.lineStart());
        assertEquals(12, finding.lineEnd());
        assertEquals("Found reliance on default encoding in com.example.Foo.read()", finding.message());
    }

    @Test
    void fallsBackToShortMessageThenType() throws Exception {
        Path report = writeReport("""
                <?xml version="1.0" encoding="UTF-8"?>
                <BugCollection>
                  <BugInstance type="NP_NULL_ON_SOME_PATH" priority="1">
                    <ShortMessage>Possible null pointer dereference</ShortMessage>
                  </BugInstance>
                  <BugInstance type="UWF_UNWRITTEN_FIELD" priority="3"/>
                </BugCollection>
                """);

        List<ToolFinding> findings = parser.parse(report, workspace(List.of("pom.xml")));

        assertEquals(2, findings.size());
        assertEquals("Possible null pointer dereference", findings.get(0).message());
        assertEquals(ReviewSeverity.CRITICAL, findings.get(0).severity());
        assertEquals("UWF_UNWRITTEN_FIELD", findings.get(1).message());
        assertEquals(ReviewSeverity.MINOR, findings.get(1).severity());
    }

    @Test
    void producesFileLevelFindingWhenLineNumbersAreMissing() throws Exception {
        Path report = writeReport("""
                <?xml version="1.0" encoding="UTF-8"?>
                <BugCollection>
                  <BugInstance type="MS_SHOULD_BE_FINAL" priority="2">
                    <LongMessage>Field should be final</LongMessage>
                    <SourceLine classname="com.example.Bar" sourcefile="Bar.java"
                                sourcepath="com/example/Bar.java"/>
                  </BugInstance>
                </BugCollection>
                """);

        List<ToolFinding> findings = parser.parse(report, workspace(
                List.of("pom.xml", "src/main/java/com/example/Bar.java")));

        assertEquals(1, findings.size());
        assertEquals("src/main/java/com/example/Bar.java", findings.get(0).filePath());
        assertEquals(0, findings.get(0).lineStart());
        assertEquals(0, findings.get(0).lineEnd());
    }

    @Test
    void mapsPackageRelativeSourcePathToMultiModuleRepositoryPath() throws Exception {
        Path report = writeReport("""
                <?xml version="1.0" encoding="UTF-8"?>
                <BugCollection>
                  <BugInstance type="DM_DEFAULT_ENCODING" priority="2">
                    <SourceLine classname="a.Service" primary="true" start="5" end="5"
                                sourcefile="Service.java" sourcepath="a/Service.java"/>
                  </BugInstance>
                </BugCollection>
                """);

        List<ToolFinding> findings = parser.parse(report, workspace(List.of(
                "pom.xml",
                "module-a/src/main/java/a/Service.java",
                "module-b/src/main/java/b/Service.java")));

        assertEquals("module-a/src/main/java/a/Service.java", findings.get(0).filePath());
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
                <BugCollection>
                  <BugInstance type="X" priority="2">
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
