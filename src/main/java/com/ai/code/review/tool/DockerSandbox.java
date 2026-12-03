package com.ai.code.review.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Runs one command inside a throwaway Docker container: only the source workspace
 * is mounted, the container root filesystem is read-only, CPU/memory/PID/time are
 * capped, no secrets are passed, and the container is always removed.
 *
 * Container processes are never executed on the host; a missing sandbox raises
 * {@link SandboxUnavailableException} instead.
 */
public class DockerSandbox {

    private static final Logger log = LoggerFactory.getLogger(DockerSandbox.class);

    private static final Duration PREFLIGHT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REMOVE_TIMEOUT = Duration.ofSeconds(30);
    private static final int MAX_CAPTURED_BYTES = 64 * 1024;
    private static final String NETWORK_NONE = "none";
    private static final String NETWORK_BRIDGE = "bridge";

    private final ToolLimits limits;

    public DockerSandbox(ToolLimits limits) {
        this.limits = limits;
    }

    /** Image the sandbox runs; the image must exist locally, it is never pulled during analysis. */
    public String image() {
        return limits.dockerImage();
    }

    /** Preflight: the Docker CLI and daemon must both answer before any container is started. */
    public boolean isAvailable() {
        return cliSucceeds(List.of("docker", "version", "--format", "{{.Server.Version}}"));
    }

    /** Preflight: the sandbox image must already be built on this host. */
    public boolean hasImage() {
        return cliSucceeds(List.of("docker", "image", "inspect", image()));
    }

    /**
     * Runs {@code command} in a fresh container with the workspace mounted at
     * {@code /workspace}. On timeout the container process is killed and the
     * result is marked {@code timedOut}.
     */
    public SandboxResult run(Path workspaceRoot, List<String> command, Duration timeout) {
        String containerName = "acr-static-analysis-" + UUID.randomUUID();
        List<String> dockerCommand = dockerCommand(containerName, workspaceRoot, command);
        ProcessBuilder builder = cliProcessBuilder(dockerCommand);
        Process process = null;
        try {
            process = builder.start();
            Capture stdout = new Capture(process.getInputStream());
            Capture stderr = new Capture(process.getErrorStream());
            stdout.start();
            stderr.start();
            boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(REMOVE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                log.warn("Static-analysis container {} was killed after {}", containerName, timeout);
            }
            stdout.await();
            stderr.await();
            return new SandboxResult(finished ? process.exitValue() : -1, stdout.text(), stderr.text(), !finished);
        } catch (IOException e) {
            throw new ToolOutputException("Failed to start the static-analysis container: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            throw new ToolOutputException("Interrupted while running the static-analysis container", e);
        } finally {
            removeContainer(containerName);
        }
    }

    private boolean cliSucceeds(List<String> command) {
        try {
            Process process = cliProcessBuilder(command).redirectErrorStream(true).start();
            if (!process.waitFor(PREFLIGHT_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException e) {
            log.debug("Docker CLI check {} failed: {}", command, e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * The CLI inherits no application secrets. It keeps only what it needs to reach its own
     * daemon (its home for the Docker context, plus an explicit host/config); the container's
     * HOME and Maven settings are passed separately with {@code -e}.
     */
    private static ProcessBuilder cliProcessBuilder(List<String> command) {
        ProcessBuilder builder = new ProcessBuilder(command);
        Map<String, String> parent = System.getenv();
        builder.environment().clear();
        for (String name : List.of("PATH", "HOME", "DOCKER_HOST", "DOCKER_CONFIG")) {
            String value = parent.get(name);
            if (value != null && !value.isBlank()) {
                builder.environment().put(name, value);
            }
        }
        return builder;
    }

    /** Builds the {@code docker run} argument list for one in-container command. */
    List<String> dockerCommand(String containerName, Path workspaceRoot, List<String> command) {
        Path workspace = workspaceRoot.toAbsolutePath().normalize();
        List<String> args = new ArrayList<>(List.of(
                "docker", "run", "--rm",
                "--name", containerName,
                "--user", containerUser(workspace),
                "-v", workspace + ":" + RepositoryPaths.CONTAINER_WORKSPACE + ":rw",
                "-w", RepositoryPaths.CONTAINER_WORKSPACE,
                "--network", networkMode(),
                "--cpus", Double.toString(limits.cpus()),
                "--memory", memoryMegabytes() + "m",
                "--pids-limit", Integer.toString(limits.pidsLimit()),
                "--read-only",
                "--tmpfs", "/tmp:rw,size=256m,mode=1777",
                "-e", "HOME=/tmp",
                "-e", "MAVEN_CONFIG=/tmp/.m2",
                "-e", "MAVEN_OPTS=-Xmx" + heapMegabytes() + "m",
                limits.dockerImage()));
        args.addAll(command);
        return List.copyOf(args);
    }

    /**
     * The container runs as the workspace owner so the bind mount stays writable.
     * Root-owned workspaces fail closed instead of running the reviewed build as root.
     *
     * shortcut: the container uid must match the host workspace owner; upgrade by copying the
     * workspace into the container or by using a rootless user-namespace remap.
     */
    private static String containerUser(Path workspaceRoot) {
        try {
            int uid = ((Number) Files.getAttribute(workspaceRoot, "unix:uid")).intValue();
            int gid = ((Number) Files.getAttribute(workspaceRoot, "unix:gid")).intValue();
            if (uid == 0) {
                throw new SandboxUnavailableException(
                        "workspace owned by root; run the application as a non-root user: " + workspaceRoot);
            }
            return uid + ":" + gid;
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException | ClassCastException e) {
            throw new SandboxUnavailableException(
                    "cannot resolve workspace owner uid/gid for " + workspaceRoot + ": " + e.getMessage());
        }
    }

    // shortcut: a repository URL only switches the container from "no network" to the default
    // bridge network; there is no egress allowlist yet. Upgrade to a filtering egress proxy that
    // only allows the configured Maven repository host.
    private String networkMode() {
        String repositoryUrl = limits.mavenRepositoryUrl();
        return repositoryUrl == null || repositoryUrl.isBlank() ? NETWORK_NONE : NETWORK_BRIDGE;
    }

    private long memoryMegabytes() {
        return Math.max(64, limits.memoryBytes() >> 20);
    }

    private long heapMegabytes() {
        return Math.max(64, memoryMegabytes() * 3 / 4);
    }

    private void removeContainer(String containerName) {
        try {
            Process process = cliProcessBuilder(List.of("docker", "rm", "-f", containerName))
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(REMOVE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
            }
        } catch (IOException e) {
            log.debug("Failed to remove static-analysis container {}: {}", containerName, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Bounded reader: keeps at most {@link #MAX_CAPTURED_BYTES} of one stream. */
    private static final class Capture {

        private final InputStream stream;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private Thread thread;

        private Capture(InputStream stream) {
            this.stream = stream;
        }

        private void start() {
            thread = Thread.ofVirtual().unstarted(this::drain);
            thread.start();
        }

        private void drain() {
            byte[] chunk = new byte[8192];
            try (stream) {
                int read;
                while ((read = stream.read(chunk)) >= 0) {
                    int allowed = MAX_CAPTURED_BYTES - buffer.size();
                    if (allowed > 0) {
                        buffer.write(chunk, 0, Math.min(read, allowed));
                    }
                }
            } catch (IOException e) {
                log.debug("Container output stream ended early: {}", e.getMessage());
            }
        }

        private void await() {
            try {
                thread.join(REMOVE_TIMEOUT.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private String text() {
            return buffer.toString(StandardCharsets.UTF_8);
        }
    }
}
