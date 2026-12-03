package com.ai.code.review.tool;

import com.ai.code.review.contract.BuildSystem;
import com.ai.code.review.contract.ReviewSeverity;
import com.ai.code.review.contract.SourceWorkspace;
import com.ai.code.review.contract.ToolExecutionResult;
import com.ai.code.review.contract.ToolExecutionStatus;
import com.ai.code.review.contract.ToolFinding;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link StaticAnalysisService}: status mapping, diagnostics, and the
 * one-analysis-per-workspace budget, using a fake sandbox so no Docker is needed.
 */
class StaticAnalysisServiceTest {

    private static final ToolLimits LIMITS = new ToolLimits(
            Duration.ofMinutes(5), Duration.ofMinutes(5), "sandbox:test",
            null, 512L * 1024 * 1024, 1.0, 64);
    private static final String CONTAINER_WORKSPACE = "/workspace";

    @TempDir
    Path workspaceRoot;

    @Test
    void returnsUnsupportedWithoutCallingDockerForNonMavenWorkspace() throws Exception {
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
                writeSpotBugsReport(root, command, "1");
            } else {
                writeCheckstyleReport(root, command);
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
    void returnsPartialWithDiagnosticsWhenCompileFailsButCheckstyleStillRuns() throws Exception {
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.responder = (root, command) -> {
            if (isCompile(command)) {
                return new SandboxResult(1, "", "[ERROR] cannot find symbol", false);
            }
            writeCheckstyleReport(root, command);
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
    void marksTimedOutToolAsFailedWithDiagnostic() throws Exception {
        FakeSandbox sandbox = new FakeSandbox();
        sandbox.responder = (root, command) -> {
            if (isCompile(command)) {
                return new SandboxResult(0, "", "", false);
            }
            if (isSpotBugs(command)) {
                writeSpotBugsReport(root, command, "2");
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
                writeSpotBugsReport(root, command, "3");
            } else {
                writeCheckstyleReport(root, command);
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
                List.of("pom.xml", "src/main/java/com/example/Foo.java", "src/main/java/com/example/Bar.java"));
    }

    private static boolean isCompile(List<String> command) {
        return command.contains("compile");
    }

    private static boolean isSpotBugs(List<String> command) {
        return command.stream().anyMatch(arg -> arg.endsWith(":spotbugs"));
    }

    private static void writeSpotBugsReport(Path root, List<String> command, String priority) {
        try {
            Path file = hostPath(root, argumentValue(command, "-Dspotbugs.outputDirectory="))
                    .resolve("spotbugsXml.xml");
            Files.createDirectories(file.getParent());
            Files.writeString(file, """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <BugCollection>
                      <BugInstance type="DM_DEFAULT_ENCODING" priority="%s">
                        <LongMessage>Found reliance on default encoding</LongMessage>
                        <SourceLine classname="com.example.Foo" primary="true" start="4" end="4"
                                    sourcefile="Foo.java" sourcepath="com/example/Foo.java"/>
                      </BugInstance>
                    </BugCollection>
                    """.formatted(priority));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void writeCheckstyleReport(Path root, List<String> command) {
        try {
            Path file = hostPath(root, argumentValue(command, "-Dcheckstyle.output.file="));
            Files.createDirectories(file.getParent());
            Files.writeString(file, """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <checkstyle version="10.20.1">
                      <file name="/workspace/src/main/java/com/example/Foo.java">
                        <error line="2" severity="warning" message="Missing a Javadoc comment."
                               source="com.puppycrawl.tools.checkstyle.checks.javadoc.MissingJavadocMethodCheck"/>
                      </file>
                    </checkstyle>
                    """);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String argumentValue(List<String> command, String prefix) {
        return command.stream()
                .filter(arg -> arg.startsWith(prefix))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(prefix + " missing in " + command))
                .substring(prefix.length());
    }

    private static Path hostPath(Path root, String containerPath) {
        assertTrue(containerPath.startsWith(CONTAINER_WORKSPACE + "/"), containerPath);
        return root.resolve(containerPath.substring(CONTAINER_WORKSPACE.length() + 1));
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
