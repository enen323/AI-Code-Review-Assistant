package com.ai.code.review.scm.gitlab;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * GitLab connection settings bound from the {@code gitlab.*} configuration prefix.
 */
@ConfigurationProperties(prefix = "gitlab")
public record GitLabProperties(
    String baseUrl,
    String token,
    String webhookSecret,
    Duration connectTimeout,
    Duration readTimeout
) {}
