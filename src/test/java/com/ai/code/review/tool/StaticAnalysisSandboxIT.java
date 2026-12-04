package com.ai.code.review.tool;

import com.ai.code.review.contract.BuildSystem;
import com.ai.code.review.contract.SourceWorkspace;
import com.ai.code.review.contract.ToolExecutionResult;
import com.ai.code.review.contract.ToolExecutionStatus;
import com.ai.code.review.contract.ToolFinding;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real sandbox integration test: Maven compile, SpotBugs, and Checkstyle inside a
 * throwaway Docker container. Skipped with a clear message when Docker is missing;
 * the P0 acceptance environment makes Docker mandatory (Task 11).
 */
class StaticAnalysisSandboxIT {

    private static final String FIXTURE_SOURCE = "src/main/java/com/example/fixture/Defective.java";
    private static final ToolLimits LIMITS = new ToolLimits(
            Duration.ofMinutes(3),
            Duration.ofMinutes(3),
            System.getProperty("review.tool.image", ToolLimits.DEFAULT_DOCKER_IMAGE),
            null,
            1024L * 1024 * 1024,
            1.0,
            256);

    @TempDir
    Path workspaceRoot;

    @Test
    void parsesRealSpotBugsAndCheckstyleFindingsInSandbox() throws Exception {
        DockerSandbox preflight = new DockerSandbox(LIMITS);
        Assumptions.assumeTrue(preflight.isAvailable(),
                "Docker is not available; skipping the real static-analysis sandbox IT");
        Assumptions.assumeTrue(preflight.hasImage(),
                "Sandbox image " + LIMITS.dockerImage() + " is not built; run: docker build -t "
                        + LIMITS.dockerImage() + " sandbox/");

        copyFixture();
        RecordingSandbox sandbox = new RecordingSandbox(LIMITS);
        StaticAnalysisService service = new StaticAnalysisService(
                sandbox, new MavenStaticAnalysisRunner(sandbox, LIMITS));

        ToolExecutionResult result = service.analyze(workspace());

        assertTrue(result.status() == ToolExecutionStatus.SUCCESS || result.status() == ToolExecutionStatus.PARTIAL,
                () -> "unexpected status " + result.status() + " " + result.diagnostics());
        List<ToolFinding> spotBugs = result.findings().stream()
                .filter(finding -> finding.tool().equals("spotbugs")).toList();
        List<ToolFinding> checkstyle = result.findings().stream()
                .filter(finding -> finding.tool().equals("checkstyle")).toList();
        assertFalse(spotBugs.isEmpty(), () -> "no real SpotBugs findings: " + result.diagnostics());
        assertFalse(checkstyle.isEmpty(), () -> "no real Checkstyle findings: " + result.diagnostics());
        assertTrue(result.findings().stream().allMatch(finding -> finding.filePath().equals(FIXTURE_SOURCE)),
                () -> "findings must map to repository-relative paths: " + result.findings());

        assertTrue(sandbox.containerCommands.stream().anyMatch(command -> command.contains(
                        "org.codehaus.mojo:spotbugs-maven-plugin:4.8.6.4:spotbugs")),
                () -> "pinned SpotBugs coordinate missing: " + sandbox.containerCommands);
        assertTrue(sandbox.containerCommands.stream().anyMatch(command -> command.contains(
                        "org.apache.maven.plugins:maven-checkstyle-plugin:3.6.0:check")),
                () -> "pinned Checkstyle coordinate missing: " + sandbox.containerCommands);

        List<String> dockerCommand = sandbox.dockerCommand("acr-it-check", workspaceRoot,
                sandbox.containerCommands.get(0));
        assertTrue(dockerCommand.contains("--rm"), dockerCommand.toString());
        assertTrue(dockerCommand.contains("--read-only"), dockerCommand.toString());
        assertTrue(dockerCommand.contains("none"), dockerCommand.toString());
        assertTrue(dockerCommand.contains(workspaceRoot.toAbsolutePath().normalize() + ":/workspace:rw"),
                dockerCommand.toString());
        assertFalse(dockerCommand.toString().contains("docker.sock"), dockerCommand.toString());
        assertFalse(dockerCommand.contains("--user") && dockerCommand.contains("0:0"), dockerCommand.toString());
        assertTrue(result.duration().isPositive());

        writeSuccessMarker(dockerCommand);
    }

    /**
     * CI fails the job when this marker is missing: a skipped sandbox IT is never
     * accepted as proof that the real SpotBugs/Checkstyle run happened.
     */
    private static void writeSuccessMarker(List<String> dockerCommand) throws IOException {
        Path marker = Path.of("target", "static-analysis-sandbox.ok");
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, String.join(" ", dockerCommand) + "\n");
    }

    private void copyFixture() throws IOException, URISyntaxException {
        Path fixture = Path.of(getClass().getResource("/fixtures/static-analysis").toURI());
        try (Stream<Path> paths = Files.walk(fixture)) {
            for (Path source : paths.toList()) {
                Path target = workspaceRoot.resolve(fixture.relativize(source).toString());
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target);
                }
            }
        }
    }

    private SourceWorkspace workspace() throws IOException {
        List<String> files = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(workspaceRoot)) {
            for (Path path : paths.toList()) {
                if (Files.isRegularFile(path)) {
                    files.add(workspaceRoot.relativize(path).toString().replace('\\', '/'));
                }
            }
        }
        return new SourceWorkspace(workspaceRoot, "source-sha", "target-sha", BuildSystem.MAVEN, files);
    }

    /** Records in-container commands while still delegating to the real Docker sandbox. */
    private static final class RecordingSandbox extends DockerSandbox {

        private final List<List<String>> containerCommands = new ArrayList<>();

        private RecordingSandbox(ToolLimits limits) {
            super(limits);
        }

        @Override
        public SandboxResult run(Path workspaceRoot, List<String> command, Duration timeout) {
            containerCommands.add(List.copyOf(command));
            return super.run(workspaceRoot, command, timeout);
        }
    }
}
