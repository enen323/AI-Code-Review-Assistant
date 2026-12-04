package com.ai.code.review.bootstrap.config;

import com.ai.code.review.contract.CommentPublicationStore;
import com.ai.code.review.contract.ReviewEventStore;
import com.ai.code.review.scm.gitlab.CommentPublicationRepository;
import com.ai.code.review.scm.gitlab.ReviewEventStateRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;

/**
 * Wires the application module's persistence ports. The GitLab adapters are
 * plain classes, so they need explicit bean definitions with a {@link JdbcTemplate}.
 */
@Configuration
public class ApplicationConfiguration {

    @Bean
    public ReviewEventStore reviewEventStore(JdbcTemplate jdbcTemplate,
                                             ReviewProperties properties) {
        Duration maxInProgress = properties.maxInProgress() == null
                ? ReviewEventStateRepository.DEFAULT_MAX_IN_PROGRESS
                : properties.maxInProgress();
        return new ReviewEventStateRepository(jdbcTemplate, maxInProgress);
    }

    @Bean
    public CommentPublicationStore commentPublicationStore(JdbcTemplate jdbcTemplate) {
        return new CommentPublicationRepository(jdbcTemplate);
    }
}
