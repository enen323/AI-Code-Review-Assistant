package com.ai.code.review.tool;

import org.junit.jupiter.api.Assumptions;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the {@link DockerSandbox} container command: locked-down flags, no
 * host secrets or Docker socket, restricted network, and fail-closed user resolution.
 */
class DockerSandboxCommandTest {

    private static final ToolLimits LIMITS = new ToolLimits(
            Duration.ofMinutes(5), Duration.ofMinutes(2), "sandbox:test", null,
            512L * 1024 * 1024, 1.5, 64);
    private static final List<String> MAVEN = List.of("mvn", "-B", "compile");

    @TempDir
    Path workspaceRoot;

    @Test
    void buildsLockedDownContainerCommand() throws IOException {
        Assumptions.assumeFalse(ownedByRoot(workspaceRoot), "temp workspace is owned by root");
        List<String> command = new DockerSandbox(LIMITS).dockerCommand("acr-test", workspaceRoot, MAVEN);

        assertTrue(command.contains("--rm"));
        assertTrue(command.contains("--read-only"));
        assertTrue(command.contains("--tmpfs"));
        assertEquals("none", valueAfter(command, "--network"));
        assertEquals("1.5", valueAfter(command, "--cpus"));
        assertEquals("512m", valueAfter(command, "--memory"));
        assertEquals("64", valueAfter(command, "--pids-limit"));
        assertEquals(workspaceRoot.toAbsolutePath().normalize() + ":/workspace:rw", valueAfter(command, "-v"));
        assertEquals("/workspace", valueAfter(command, "-w"));
        assertEquals("sandbox:test", command.get(command.size() - MAVEN.size() - 1));
        assertEquals(MAVEN, command.subList(command.size() - MAVEN.size(), command.size()));

        String user = valueAfter(command, "--user");
        assertFalse(user.startsWith("0:"), "container must not run as root: " + user);
        assertFalse(command.toString().contains("docker.sock"), command.toString());
        List<String> environment = environmentArguments(command);
        assertTrue(environment.stream().allMatch(entry -> entry.startsWith("HOME=/tmp")
                        || entry.startsWith("MAVEN_CONFIG=/tmp/.m2")
                        || entry.startsWith("MAVEN_OPTS=-Xmx")),
                environment.toString());
    }

    @Test
    void usesRestrictedBridgeNetworkOnlyWhenRepositoryUrlIsConfigured() throws IOException {
        Assumptions.assumeFalse(ownedByRoot(workspaceRoot), "temp workspace is owned by root");
        ToolLimits withRepository = new ToolLimits(LIMITS.timeout(), LIMITS.compileTimeout(),
                LIMITS.dockerImage(), "https://repo.maven.apache.org/maven2",
                LIMITS.memoryBytes(), LIMITS.cpus(), LIMITS.pidsLimit());

        List<String> command = new DockerSandbox(withRepository).dockerCommand("acr-test", workspaceRoot, MAVEN);

        assertEquals("bridge", valueAfter(command, "--network"));
    }

    @Test
    void failsClosedWhenWorkspaceOwnerCannotBeResolved() {
        DockerSandbox sandbox = new DockerSandbox(LIMITS);

        SandboxUnavailableException error = assertThrows(SandboxUnavailableException.class,
                () -> sandbox.dockerCommand("acr-test", workspaceRoot.resolve("absent"), MAVEN));

        assertTrue(error.getMessage().contains("uid/gid"), error.getMessage());
    }

    private static boolean ownedByRoot(Path path) throws IOException {
        return ((Number) Files.getAttribute(path, "unix:uid")).intValue() == 0;
    }

    private static String valueAfter(List<String> command, String flag) {
        int index = command.indexOf(flag);
        assertTrue(index >= 0, flag + " missing in " + command);
        return command.get(index + 1);
    }

    private static List<String> environmentArguments(List<String> command) {
        List<String> entries = new ArrayList<>();
        for (int i = 0; i < command.size() - 1; i++) {
            if ("-e".equals(command.get(i))) {
                entries.add(command.get(i + 1));
            }
        }
        return entries;
    }
}
