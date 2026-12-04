package com.ai.code.review.bootstrap.config;

import com.ai.code.review.contract.CommentPublicationStore;
import com.ai.code.review.contract.ReviewEventStore;
import com.ai.code.review.scm.gitlab.CommentPublicationRepository;
import com.ai.code.review.scm.gitlab.ReviewEventStateRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    private static final Logger log = LoggerFactory.getLogger(ApplicationConfiguration.class);

    @Bean
    public ReviewEventStore reviewEventStore(JdbcTemplate jdbcTemplate,
                                             ReviewProperties properties) {
        return new ReviewEventStateRepository(jdbcTemplate, maxInProgress(properties));
    }

    @Bean
    public CommentPublicationStore commentPublicationStore(JdbcTemplate jdbcTemplate) {
        return new CommentPublicationRepository(jdbcTemplate);
    }

    /** A non-positive maximum would make every running review look abandoned. */
    private static Duration maxInProgress(ReviewProperties properties) {
        Duration configured = properties.claim() == null ? null : properties.claim().maxInProgress();
        if (configured == null) {
            return ReviewEventStateRepository.DEFAULT_MAX_IN_PROGRESS;
        }
        if (configured.isZero() || configured.isNegative()) {
            log.warn("review.claim.max-in-progress must be positive, got {}; using {}",
                    configured, ReviewEventStateRepository.DEFAULT_MAX_IN_PROGRESS);
            return ReviewEventStateRepository.DEFAULT_MAX_IN_PROGRESS;
        }
        return configured;
    }
}
