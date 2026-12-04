package com.ai.code.review.bootstrap.config;

import com.ai.code.review.tool.ToolLimits;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Review resource limits bound from the {@code review.*} configuration prefix.
 * Missing values are resolved to defaults by {@link ContextConfiguration} for the
 * context limits and by {@link ToolConfiguration} for the sandbox limits.
 */
@ConfigurationProperties(prefix = "review")
public record ReviewProperties(
        Long maxArchiveBytes,
        Integer maxArchiveEntries,
        Long maxFileBytes,
        Integer contextLinesBefore,
        Integer contextLinesAfter,
        Integer maxRelatedFiles,
        Integer maxGraphNodes,
        Integer maxGraphEdges,
        Integer maxConcurrency,
        Claim claim,
        Tool tool
) {

    /** Claim settings bound from {@code review.claim.*}. */
    public record Claim(
            Duration maxInProgress
    ) {}

    /** Sandbox settings bound from {@code review.tool.*}; unset values fall back to {@link ToolLimits}. */
    public record Tool(
            String image,
            Duration timeout,
            Duration compileTimeout,
            Long memoryBytes,
            Double cpus,
            Integer pidsLimit,
            String mavenRepositoryUrl
    ) {
        public Tool {
            image = image == null || image.isBlank() ? ToolLimits.DEFAULT_DOCKER_IMAGE : image;
            timeout = timeout == null ? ToolLimits.DEFAULT_TIMEOUT : timeout;
            compileTimeout = compileTimeout == null ? ToolLimits.DEFAULT_COMPILE_TIMEOUT : compileTimeout;
            memoryBytes = memoryBytes == null ? ToolLimits.DEFAULT_MEMORY_BYTES : memoryBytes;
            cpus = cpus == null ? ToolLimits.DEFAULT_CPUS : cpus;
            pidsLimit = pidsLimit == null ? ToolLimits.DEFAULT_PIDS_LIMIT : pidsLimit;
        }
    }
}
