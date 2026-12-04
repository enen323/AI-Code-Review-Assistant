package com.ai.code.review.bootstrap.config;

import com.ai.code.review.contract.ReviewEventStore;
import com.ai.code.review.scm.gitlab.ReviewEventStateRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Wires the application module's persistence port. The GitLab adapter is a
 * plain class, so it needs an explicit bean definition with a {@link JdbcTemplate}.
 */
@Configuration
public class ApplicationConfiguration {

    @Bean
    public ReviewEventStore reviewEventStore(JdbcTemplate jdbcTemplate) {
        return new ReviewEventStateRepository(jdbcTemplate);
    }
}
