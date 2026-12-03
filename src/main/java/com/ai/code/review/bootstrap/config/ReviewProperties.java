package com.ai.code.review.bootstrap.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Review resource limits bound from the {@code review.*} configuration prefix.
 * Missing values are resolved to defaults by {@link ContextConfiguration}.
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
        Duration toolTimeout,
        Integer maxConcurrency
) {}
