package com.ai.code.review.tool;

import java.time.Duration;

/**
 * Limits for one sandboxed static-analysis run, bound from {@code review.tool.*}
 * in {@code bootstrap.config.ToolConfiguration}.
 */
public record ToolLimits(
        Duration timeout,
        Duration compileTimeout,
        String dockerImage,
        String mavenRepositoryUrl,
        long memoryBytes,
        double cpus,
        int pidsLimit
) {

    public static final String DEFAULT_DOCKER_IMAGE = "ai-code-review/sandbox:maven-jdk21";
    public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);
    public static final Duration DEFAULT_COMPILE_TIMEOUT = Duration.ofMinutes(5);
    public static final long DEFAULT_MEMORY_BYTES = 1024L * 1024 * 1024;
    public static final double DEFAULT_CPUS = 2.0;
    public static final int DEFAULT_PIDS_LIMIT = 512;
}
