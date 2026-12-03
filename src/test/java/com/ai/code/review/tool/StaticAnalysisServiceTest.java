package com.ai.code.review.tool;

import com.ai.code.review.contract.BuildSystem;
import com.ai.code.review.contract.ReviewSeverity;
import com.ai.code.review.contract.SourceWorkspace;
import com.ai.code.review.contract.ToolExecutionResult;
import com.ai.code.review.contract.ToolExecutionStatus;
import com.ai.code.review.contract.ToolFinding;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link StaticAnalysisService}: status mapping, diagnostics, per-module
 * report collection, and the one-analysis-per-workspace budget, using a fake
 * sandbox so no Docker is needed.
 */
class StaticAnalysisServiceTest {

    private static final ToolLimits LIMITS = new ToolLimits(
            Duration.ofMinutes(5), Duration.ofMinutes(5), "sandbox:test",
            null, 512L * 1024 * 1024, 1.0, 64);
    private static final String FOO = "src/main/java/com/example/Foo.java";
    private static final String FOO_IN_CONTAINER = "/workspace/" + FOO;

    @TempDir
    Path workspaceRoot;

    @Test
    void returnsUnsupportedWithoutCallingDockerForNonMavenWorkspace() {
        FakeSandbox sandbox = new FakeSandbox();
        ToolExecutionResult result = service(sandbox).analyze(
                new SourceWorkspace(workspaceRoot, "s", "t", BuildSystem.OTHER, List.of()));

        assertEquals(ToolExecutionStatus.UNSUPPORTED, result.status());
        assertTrue(result.findings().isEmpty());
        assertFalse(result.diagnostics().isEmpty());
        assertTrue(sandbox.commands.isEmpty(), "must not start a container for non-Maven builds");
    }

    @Test
    void returnsSandboxUnavailableWhenDockerIsMissing() throws Exception {
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.available = false;

        ToolExecutionResult result = service(sandbox).analyze(mavenWorkspace());

        assertEquals(ToolExecutionStatus.SANDBOX_UNAVAILABLE, result.status());
        assertFalse(result.diagnostics().isEmpty());
        assertTrue(sandbox.commands.isEmpty(), "must not attempt a container when Docker is unavailable");
    }

    @Test
    void returnsSandboxUnavailableWhenSandboxImageIsMissing() throws Exception {
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.imageAvailable = false;

        ToolExecutionResult result = service(sandbox).analyze(mavenWorkspace());

        assertEquals(ToolExecutionStatus.SANDBOX_UNAVAILABLE, result.status());
        assertTrue(result.diagnostics().get(0).contains("sandbox:test"), result.diagnostics().toString());
        assertTrue(sandbox.commands.isEmpty(), "must not attempt a container without the sandbox image");
    }

    @Test
    void returnsSandboxUnavailableWhenContainerUserCannotBeResolved() throws Exception {
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.responder = (root, command) -> {
            throw new SandboxUnavailableException("workspace owned by root; run the application as a non-root user");
        };

        ToolExecutionResult result = service(sandbox).analyze(mavenWorkspace());

        assertEquals(ToolExecutionStatus.SANDBOX_UNAVAILABLE, result.status());
        assertTrue(result.diagnostics().get(0).contains("non-root user"), result.diagnostics().toString());
    }

    @Test
    void returnsSuccessWhenBothToolsProduceUsableXml() throws Exception {
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.responder = (root, command) -> {
            if (isCompile(command)) {
                return new SandboxResult(0, "", "", false);
            }
            if (isSpotBugs(command)) {
                writeSpotBugsReport(root, "1", "com/example/Foo.java");
            } else {
                writeCheckstyleReport(root, FOO_IN_CONTAINER);
            }
            return new SandboxResult(0, "", "", false);
        };

        ToolExecutionResult result = service(sandbox).analyze(mavenWorkspace());

        assertEquals(ToolExecutionStatus.SUCCESS, result.status());
        assertEquals(2, result.findings().size());
        assertTrue(result.findings().stream()
                .anyMatch(f -> f.tool().equals("spotbugs") && f.severity() == ReviewSeverity.CRITICAL));
        assertTrue(result.findings().stream().anyMatch(f -> f.tool().equals("checkstyle")));
        assertTrue(result.diagnostics().isEmpty(), result.diagnostics().toString());
    }

    @Test
    void collectsFindingsFromEveryModuleReport() throws Exception {
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.responder = (root, command) -> {
            if (isCompile(command)) {
                return new SandboxResult(0, "", "", false);
            }
            if (isSpotBugs(command)) {
                writeSpotBugsReport(root.resolve("module-a"), "2", "a/Service.java");
                writeSpotBugsReport(root.resolve("module-b"), "2", "b/Service.java");
            } else {
                writeCheckstyleReport(root.resolve("module-a"), "/workspace/module-a/src/main/java/a/Service.java");
                writeCheckstyleReport(root.resolve("module-b"), "/workspace/module-b/src/main/java/b/Service.java");
            }
            return new SandboxResult(0, "", "", false);
        };

        ToolExecutionResult result = service(sandbox).analyze(multiModuleWorkspace());

        assertEquals(ToolExecutionStatus.SUCCESS, result.status(), result.diagnostics().toString());
        assertEquals(4, result.findings().size());
        assertEquals(List.of(
                        "module-a/src/main/java/a/Service.java",
                        "module-b/src/main/java/b/Service.java"),
                result.findings().stream()
                        .filter(finding -> finding.tool().equals("spotbugs"))
                        .map(ToolFinding::filePath)
                        .sorted()
                        .toList());
        assertEquals(2, result.findings().stream()
                .filter(finding -> finding.tool().equals("checkstyle"))
                .map(ToolFinding::filePath)
                .distinct()
                .count());
    }

    @Test
    void ignoresReportsThatExistedBeforeTheRun() throws Exception {
        SourceWorkspace workspace = mavenWorkspace();
        // The reviewed repository ships crafted reports; they must never be parsed as this run's output.
        writeSpotBugsReport(workspaceRoot, "2", "com/example/Foo.java");
        writeCheckstyleReport(workspaceRoot, FOO_IN_CONTAINER);
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.responder = (root, command) -> new SandboxResult(0, "", "", false);

        ToolExecutionResult result = service(sandbox).analyze(workspace);

        assertEquals(ToolExecutionStatus.FAILED, result.status(), result.diagnostics().toString());
        assertTrue(result.findings().isEmpty(), result.findings().toString());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.startsWith("spotbugs produced no report")),
                result.diagnostics().toString());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.startsWith("checkstyle produced no report")),
                result.diagnostics().toString());
    }

    @Test
    void failsToolOnNonZeroExitWithEmptyReport() throws Exception {
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.responder = (root, command) -> {
            if (isCompile(command)) {
                return new SandboxResult(0, "", "", false);
            }
            if (isSpotBugs(command)) {
                writeEmptySpotBugsReport(root);
            } else {
                writeEmptyCheckstyleReport(root);
            }
            return new SandboxResult(1, "", "[ERROR] tool failed", false);
        };

        ToolExecutionResult result = service(sandbox).analyze(mavenWorkspace());

        assertEquals(ToolExecutionStatus.FAILED, result.status(), result.diagnostics().toString());
        assertTrue(result.findings().isEmpty());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.startsWith("spotbugs failed with exit code 1")),
                result.diagnostics().toString());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.startsWith("checkstyle failed with exit code 1")),
                result.diagnostics().toString());
    }

    @Test
    void returnsPartialWithDiagnosticsWhenCompileFailsButCheckstyleStillRuns() throws Exception {
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.responder = (root, command) -> {
            if (isCompile(command)) {
                return new SandboxResult(1, "", "[ERROR] cannot find symbol", false);
            }
            writeCheckstyleReport(root, FOO_IN_CONTAINER);
            return new SandboxResult(1, "", "", false);
        };

        ToolExecutionResult result = service(sandbox).analyze(mavenWorkspace());

        assertEquals(ToolExecutionStatus.PARTIAL, result.status());
        assertEquals(1, result.findings().size());
        assertEquals("checkstyle", result.findings().get(0).tool());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("compile")),
                result.diagnostics().toString());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("spotbugs")),
                result.diagnostics().toString());
        assertTrue(sandbox.commands.stream().noneMatch(StaticAnalysisServiceTest::isSpotBugs),
                "SpotBugs must not run without a successful compile");
    }

    @Test
    void returnsFailedWhenCompileAndCheckstyleBothFail() throws Exception {
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.responder = (root, command) ->
                new SandboxResult(1, "", "[ERROR] build failure", false);

        ToolExecutionResult result = service(sandbox).analyze(mavenWorkspace());

        assertEquals(ToolExecutionStatus.FAILED, result.status());
        assertTrue(result.findings().isEmpty());
        assertFalse(result.diagnostics().isEmpty());
    }

    @Test
    void returnsFailedWhenACollaboratorThrowsUncheckedException() throws Exception {
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.responder = (root, command) -> {
            throw new IllegalStateException("sandbox exploded");
        };

        ToolExecutionResult result = service(sandbox).analyze(mavenWorkspace());

        assertEquals(ToolExecutionStatus.FAILED, result.status());
        assertTrue(result.findings().isEmpty());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.contains("sandbox exploded")),
                result.diagnostics().toString());
    }

    @Test
    void marksTimedOutToolAsFailedWithDiagnostic() throws Exception {
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.responder = (root, command) -> {
            if (isCompile(command)) {
                return new SandboxResult(0, "", "", false);
            }
            if (isSpotBugs(command)) {
                writeSpotBugsReport(root, "2", "com/example/Foo.java");
                return new SandboxResult(0, "", "", false);
            }
            return new SandboxResult(-1, "", "", true);
        };

        ToolExecutionResult result = service(sandbox).analyze(mavenWorkspace());

        assertEquals(ToolExecutionStatus.PARTIAL, result.status());
        assertEquals(1, result.findings().size());
        assertTrue(result.diagnostics().stream().anyMatch(d -> d.toLowerCase().contains("timed out")),
                result.diagnostics().toString());
    }

    @Test
    void runsOneAnalysisPerWorkspaceRegardlessOfFileCount() throws Exception {
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.responder = (root, command) -> {
            if (isCompile(command)) {
                return new SandboxResult(0, "", "", false);
            }
            if (isSpotBugs(command)) {
                writeSpotBugsReport(root, "3", "com/example/Foo.java");
            } else {
                writeCheckstyleReport(root, FOO_IN_CONTAINER);
            }
            return new SandboxResult(0, "", "", false);
        };

        service(sandbox).analyze(mavenWorkspace());

        assertEquals(1, sandbox.commands.stream().filter(StaticAnalysisServiceTest::isCompile).count(),
                "Maven compile must run exactly once per workspace");
        assertEquals(3, sandbox.commands.size());
    }

    private StaticAnalysisService service(FakeSandbox sandbox) {
        return new StaticAnalysisService(sandbox, new MavenStaticAnalysisRunner(sandbox, LIMITS));
    }

    private SourceWorkspace mavenWorkspace() throws Exception {
        Files.writeString(workspaceRoot.resolve("pom.xml"), "<project/>");
        Path source = Files.createDirectories(workspaceRoot.resolve("src/main/java/com/example"));
        Files.writeString(source.resolve("Foo.java"), "class Foo {}");
        Files.writeString(source.resolve("Bar.java"), "class Bar {}");
        return new SourceWorkspace(workspaceRoot, "s", "t", BuildSystem.MAVEN,
                List.of("pom.xml", FOO, "src/main/java/com/example/Bar.java"));
    }

    private SourceWorkspace multiModuleWorkspace() throws Exception {
        Files.writeString(workspaceRoot.resolve("pom.xml"), "<project/>");
        for (String module : List.of("module-a", "module-b")) {
            Path moduleDir = Files.createDirectories(workspaceRoot.resolve(module));
            Files.writeString(moduleDir.resolve("pom.xml"), "<project/>");
            Files.createDirectories(moduleDir.resolve("src/main/java"));
        }
        return new SourceWorkspace(workspaceRoot, "s", "t", BuildSystem.MAVEN, List.of(
                "pom.xml",
                "module-a/pom.xml",
                "module-a/src/main/java/a/Service.java",
                "module-b/pom.xml",
                "module-b/src/main/java/b/Service.java"));
    }

    private static boolean isCompile(List<String> command) {
        return command.contains("compile");
    }

    private static boolean isSpotBugs(List<String> command) {
        return command.stream().anyMatch(arg -> arg.endsWith(":spotbugs"));
    }

    private static void writeSpotBugsReport(Path moduleDir, String priority, String sourcePath) {
        write(moduleDir.resolve("target/spotbugsXml.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <BugCollection>
                  <BugInstance type="DM_DEFAULT_ENCODING" priority="%s">
                    <LongMessage>Found reliance on default encoding</LongMessage>
                    <SourceLine classname="com.example.Foo" primary="true" start="4" end="4"
                                sourcefile="Foo.java" sourcepath="%s"/>
                  </BugInstance>
                </BugCollection>
                """.formatted(priority, sourcePath));
    }

    private static void writeEmptySpotBugsReport(Path moduleDir) {
        write(moduleDir.resolve("target/spotbugsXml.xml"),
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<BugCollection/>\n");
    }

    private static void writeCheckstyleReport(Path moduleDir, String containerFile) {
        write(moduleDir.resolve("target/checkstyle-result.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <checkstyle version="10.20.1">
                  <file name="%s">
                    <error line="2" severity="warning" message="Missing a Javadoc comment."
                           source="com.puppycrawl.tools.checkstyle.checks.javadoc.MissingJavadocMethodCheck"/>
                  </file>
                </checkstyle>
                """.formatted(containerFile));
    }

    private static void writeEmptyCheckstyleReport(Path moduleDir) {
        write(moduleDir.resolve("target/checkstyle-result.xml"),
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<checkstyle version=\"10.20.1\"/>\n");
    }

    private static void write(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Fake sandbox: records commands and lets each test answer them without Docker. */
    static class FakeSandbox extends DockerSandbox {

        interface Responder {
            SandboxResult respond(Path workspaceRoot, List<String> command);
        }

        boolean available = true;
        boolean imageAvailable = true;
        final List<List<String>> commands = new ArrayList<>();
        Responder responder = (root, command) -> new SandboxResult(0, "", "", false);

        FakeSandbox() {
            super(LIMITS);
        }

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public boolean hasImage() {
            return imageAvailable;
        }

        @Override
        public SandboxResult run(Path workspaceRoot, List<String> command, Duration timeout) {
            commands.add(List.copyOf(command));
            return responder.respond(workspaceRoot, command);
        }
    }
}
