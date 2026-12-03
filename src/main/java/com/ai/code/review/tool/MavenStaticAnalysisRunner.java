package com.ai.code.review.tool;

import com.ai.code.review.contract.SourceWorkspace;
import com.ai.code.review.contract.ToolExecutionResult;
import com.ai.code.review.contract.ToolExecutionStatus;
import com.ai.code.review.contract.ToolFinding;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Runs the real Maven compile, SpotBugs, and Checkstyle inside the sandbox.
 *
 * Compiled once per workspace; SpotBugs only after a successful compile;
 * Checkstyle even when the compile fails. Every tool is invoked through
 * fully-qualified pinned coordinates, so the reviewed repository's
 * {@code pluginManagement} cannot change the tool versions.
 *
 * Each module writes its own Maven-default report ({@code target/spotbugsXml.xml},
 * {@code target/checkstyle-result.xml}); every report found after the run is
 * parsed. Stale reports are deleted first because the workspace is repository
 * controlled and could ship a crafted report.
 */
public class MavenStaticAnalysisRunner {

    static final String SPOTBUGS_PLUGIN = "org.codehaus.mojo:spotbugs-maven-plugin:4.8.6.4:spotbugs";
    static final String CHECKSTYLE_PLUGIN = "org.apache.maven.plugins:maven-checkstyle-plugin:3.6.0:check";

    private static final String MAVEN_REPO = "/opt/m2repo";
    private static final String ANALYSIS_DIR = ".static-analysis";
    private static final String CONTAINER_ANALYSIS_DIR = RepositoryPaths.CONTAINER_WORKSPACE + "/" + ANALYSIS_DIR;
    private static final String BUNDLED_CHECKSTYLE = CONTAINER_ANALYSIS_DIR + "/checkstyle-config.xml";
    private static final String BUNDLED_SPOTBUGS_EXCLUDE = CONTAINER_ANALYSIS_DIR + "/spotbugs-exclude.xml";
    private static final String SPOTBUGS_REPORT_NAME = "spotbugsXml.xml";
    private static final String CHECKSTYLE_REPORT_NAME = "checkstyle-result.xml";

    private final DockerSandbox sandbox;
    private final ToolLimits limits;
    private final SpotBugsXmlParser spotBugsParser = new SpotBugsXmlParser();
    private final CheckstyleXmlParser checkstyleParser = new CheckstyleXmlParser();

    public MavenStaticAnalysisRunner(DockerSandbox sandbox, ToolLimits limits) {
        this.sandbox = sandbox;
        this.limits = limits;
    }

    public ToolExecutionResult runMavenAnalysis(SourceWorkspace workspace) {
        long startedAt = System.nanoTime();
        Path workspaceRoot = workspace.rootPath();
        if (workspaceRoot == null || !Files.isDirectory(workspaceRoot)) {
            return new ToolExecutionResult(ToolExecutionStatus.FAILED, List.of(),
                    List.of("workspace root is not a directory: " + workspaceRoot), elapsed(startedAt));
        }

        List<ToolFinding> findings = new ArrayList<>();
        List<String> diagnostics = new ArrayList<>();
        Set<Path> untrustedReports = deleteStaleReports(workspaceRoot, diagnostics);
        int succeeded = 0;
        int failed = 0;

        if (runCompile(workspaceRoot, diagnostics)) {
            if (runSpotBugs(workspaceRoot, workspace, findings, diagnostics, untrustedReports)) {
                succeeded++;
            } else {
                failed++;
            }
        } else {
            failed++;
            diagnostics.add("spotbugs skipped: maven compile did not succeed");
        }

        if (runCheckstyle(workspaceRoot, workspace, findings, diagnostics, untrustedReports)) {
            succeeded++;
        } else {
            failed++;
        }

        ToolExecutionStatus status = succeeded == 0
                ? ToolExecutionStatus.FAILED
                : failed == 0 ? ToolExecutionStatus.SUCCESS : ToolExecutionStatus.PARTIAL;
        return new ToolExecutionResult(status, findings, diagnostics, elapsed(startedAt));
    }

    private boolean runCompile(Path workspaceRoot, List<String> diagnostics) {
        try {
            SandboxResult result = sandbox.run(workspaceRoot, compileCommand(), limits.compileTimeout());
            if (result.timedOut()) {
                diagnostics.add("maven compile timed out after " + limits.compileTimeout());
                return false;
            }
            if (result.exitCode() != 0) {
                diagnostics.add("maven compile failed with exit code " + result.exitCode() + outputTail(result));
                return false;
            }
            return true;
        } catch (SandboxUnavailableException e) {
            throw e;
        } catch (RuntimeException e) {
            diagnostics.add("maven compile failed: " + e.getMessage());
            return false;
        }
    }

    private boolean runSpotBugs(Path workspaceRoot, SourceWorkspace workspace, List<ToolFinding> findings,
                                List<String> diagnostics, Set<Path> untrustedReports) {
        try {
            prepareBundledResource("static-analysis/spotbugs-exclude.xml", BUNDLED_SPOTBUGS_EXCLUDE, workspaceRoot);
            SandboxResult result = sandbox.run(workspaceRoot, spotBugsCommand(), limits.timeout());
            if (result.timedOut()) {
                diagnostics.add("spotbugs timed out after " + limits.timeout());
                return false;
            }
            List<Path> reports = findReports(workspaceRoot, SPOTBUGS_REPORT_NAME, untrustedReports);
            if (reports.isEmpty()) {
                diagnostics.add("spotbugs produced no report (**/target/" + SPOTBUGS_REPORT_NAME + ")" + exitNote(result));
                return false;
            }
            List<ToolFinding> parsed = new ArrayList<>();
            for (Path report : reports) {
                parsed.addAll(spotBugsParser.parse(report, workspace));
            }
            findings.addAll(parsed);
            if (result.exitCode() == 0 || !parsed.isEmpty()) {
                if (result.exitCode() != 0) {
                    diagnostics.add("spotbugs exited with code " + result.exitCode() + outputTail(result));
                }
                return true;
            }
            diagnostics.add("spotbugs failed with exit code " + result.exitCode() + outputTail(result));
            return false;
        } catch (SandboxUnavailableException e) {
            throw e;
        } catch (RuntimeException e) {
            diagnostics.add("spotbugs failed: " + e.getMessage());
            return false;
        }
    }

    private boolean runCheckstyle(Path workspaceRoot, SourceWorkspace workspace, List<ToolFinding> findings,
                                  List<String> diagnostics, Set<Path> untrustedReports) {
        try {
            boolean repositoryRuleset = repositoryConfiguresCheckstyle(workspaceRoot);
            if (!repositoryRuleset) {
                prepareBundledResource("static-analysis/checkstyle.xml", BUNDLED_CHECKSTYLE, workspaceRoot);
            }
            SandboxResult result =
                    sandbox.run(workspaceRoot, checkstyleCommand(repositoryRuleset), limits.timeout());
            if (result.timedOut()) {
                diagnostics.add("checkstyle timed out after " + limits.timeout());
                return false;
            }
            List<Path> reports = findReports(workspaceRoot, CHECKSTYLE_REPORT_NAME, untrustedReports);
            if (reports.isEmpty()) {
                diagnostics.add("checkstyle produced no report (**/target/" + CHECKSTYLE_REPORT_NAME + ")"
                        + exitNote(result));
                return false;
            }
            List<ToolFinding> parsed = new ArrayList<>();
            for (Path report : reports) {
                parsed.addAll(checkstyleParser.parse(report, workspace));
            }
            findings.addAll(parsed);
            if (result.exitCode() == 0 || !parsed.isEmpty()) {
                if (result.exitCode() != 0) {
                    diagnostics.add("checkstyle exited with code " + result.exitCode() + outputTail(result));
                }
                return true;
            }
            diagnostics.add("checkstyle failed with exit code " + result.exitCode() + outputTail(result));
            return false;
        } catch (SandboxUnavailableException e) {
            throw e;
        } catch (RuntimeException e) {
            diagnostics.add("checkstyle failed: " + e.getMessage());
            return false;
        }
    }

    private List<String> compileCommand() {
        return List.of("mvn", "-B", "-ntp", "-q", "-Dmaven.repo.local=" + MAVEN_REPO, "compile");
    }

    private List<String> spotBugsCommand() {
        return List.of("mvn", "-B", "-ntp",
                "-Dmaven.repo.local=" + MAVEN_REPO,
                "-Dspotbugs.excludeFilterFile=" + BUNDLED_SPOTBUGS_EXCLUDE,
                SPOTBUGS_PLUGIN);
    }

    private List<String> checkstyleCommand(boolean repositoryRuleset) {
        List<String> command = new ArrayList<>(List.of("mvn", "-B", "-ntp",
                "-Dmaven.repo.local=" + MAVEN_REPO,
                "-Dcheckstyle.output.format=xml"));
        if (!repositoryRuleset) {
            command.add("-Dcheckstyle.config.location=" + BUNDLED_CHECKSTYLE);
        }
        command.add(CHECKSTYLE_PLUGIN);
        return List.copyOf(command);
    }

    /**
     * Deletes every candidate report that already exists, so a report shipped by the reviewed
     * repository can never be mistaken for this run's output. Returns paths that could not be
     * removed; those are never parsed.
     */
    private Set<Path> deleteStaleReports(Path workspaceRoot, List<String> diagnostics) {
        Set<Path> untrusted = new HashSet<>();
        for (Path candidate : staleReportCandidates(workspaceRoot)) {
            try {
                Files.deleteIfExists(candidate);
            } catch (IOException | RuntimeException e) {
                untrusted.add(candidate);
                diagnostics.add("could not remove pre-existing report " + candidate.getFileName()
                        + ": " + e.getMessage());
            }
        }
        return untrusted;
    }

    private List<Path> staleReportCandidates(Path workspaceRoot) {
        List<Path> candidates = new ArrayList<>();
        Path analysisDir = workspaceRoot.resolve(ANALYSIS_DIR);
        if (Files.isDirectory(analysisDir)) {
            try (Stream<Path> paths = Files.walk(analysisDir)) {
                paths.filter(Files::isRegularFile).forEach(candidates::add);
            } catch (IOException e) {
                candidates.add(analysisDir);
            }
        }
        candidates.addAll(findReports(workspaceRoot, SPOTBUGS_REPORT_NAME, Set.of()));
        candidates.addAll(findReports(workspaceRoot, CHECKSTYLE_REPORT_NAME, Set.of()));
        return candidates;
    }

    /** Maven writes one report per module into {@code <module>/target}; parse every one of them. */
    private List<Path> findReports(Path workspaceRoot, String reportName, Set<Path> untrusted) {
        try (Stream<Path> paths = Files.walk(workspaceRoot)) {
            return paths.filter(Files::isRegularFile)
                    .filter(path -> path.getParent() != null
                            && "target".equals(path.getParent().getFileName().toString()))
                    .filter(path -> reportName.equals(path.getFileName().toString()))
                    .filter(path -> !untrusted.contains(path))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new ToolOutputException("failed to scan the workspace for " + reportName + ": " + e.getMessage(), e);
        }
    }

    /** A repository that configures the plugin provides its own ruleset, which takes precedence. */
    private boolean repositoryConfiguresCheckstyle(Path workspaceRoot) {
        try (Stream<Path> paths = Files.walk(workspaceRoot)) {
            return paths.filter(Files::isRegularFile)
                    .filter(path -> "pom.xml".equals(path.getFileName().toString()))
                    .anyMatch(MavenStaticAnalysisRunner::mentionsCheckstylePlugin);
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean mentionsCheckstylePlugin(Path pom) {
        try {
            return Files.readString(pom).contains("<artifactId>maven-checkstyle-plugin</artifactId>");
        } catch (IOException e) {
            return false;
        }
    }

    /** Copies a bundled ruleset into the workspace so the container can read it by its /workspace path. */
    private void prepareBundledResource(String resource, String containerPath, Path workspaceRoot) {
        Path target = workspaceRoot.resolve(containerPath.substring(RepositoryPaths.CONTAINER_WORKSPACE.length() + 1));
        try (InputStream in = MavenStaticAnalysisRunner.class.getResourceAsStream("/" + resource)) {
            if (in == null) {
                throw new ToolOutputException("bundled static-analysis resource is missing: " + resource);
            }
            Files.createDirectories(target.getParent());
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new ToolOutputException("failed to stage bundled resource " + resource + ": " + e.getMessage(), e);
        }
    }

    private static String exitNote(SandboxResult result) {
        return result.exitCode() == 0 ? "" : " (exit code " + result.exitCode() + outputTail(result) + ")";
    }

    private static String outputTail(SandboxResult result) {
        String output = (result.stderr().isBlank() ? result.stdout() : result.stderr()).strip();
        if (output.isEmpty()) {
            return "";
        }
        String tail = output.length() <= 500 ? output : output.substring(output.length() - 500);
        return ": " + tail.replace('\n', ' ');
    }

    private static Duration elapsed(long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt);
    }
}
