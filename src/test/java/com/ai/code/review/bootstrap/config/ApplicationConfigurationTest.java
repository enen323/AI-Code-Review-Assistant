package com.ai.code.review.bootstrap.config;

import com.ai.code.review.contract.ReviewEventStore;
import com.ai.code.review.scm.gitlab.ReviewEventStateRepository;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

/**
 * Binds the documented {@code review.claim.max-in-progress} key and proves the
 * repository receives it, plus the non-positive fallback.
 */
class ApplicationConfigurationTest {

    @Test
    void documentedClaimAgeKeyBindsAndReachesTheRepository() {
        ReviewProperties properties = bind(Map.of("review.claim.max-in-progress", "5m"));

        assertEquals(Duration.ofMinutes(5), properties.claim().maxInProgress());

        ReviewEventStore store = new ApplicationConfiguration()
                .reviewEventStore(mock(JdbcTemplate.class), properties);
        assertEquals(Duration.ofMinutes(5),
                ReflectionTestUtils.getField(store, "maxInProgress"));
    }

    @Test
    void unsetClaimAgeFallsBackToTheThirtyMinuteDefault() {
        ReviewProperties properties = bind(Map.of("review.max-concurrency", 2));
        assertNull(properties.claim());

        ReviewEventStore store = new ApplicationConfiguration()
                .reviewEventStore(mock(JdbcTemplate.class), properties);

        assertEquals(ReviewEventStateRepository.DEFAULT_MAX_IN_PROGRESS,
                ReflectionTestUtils.getField(store, "maxInProgress"));
    }

    @Test
    void nonPositiveClaimAgeFallsBackToTheDefault() {
        for (String value : new String[]{"0s", "-1m"}) {
            ReviewProperties properties = bind(Map.of("review.claim.max-in-progress", value));

            ReviewEventStore store = new ApplicationConfiguration()
                    .reviewEventStore(mock(JdbcTemplate.class), properties);

            assertEquals(ReviewEventStateRepository.DEFAULT_MAX_IN_PROGRESS,
                    ReflectionTestUtils.getField(store, "maxInProgress"), value);
        }
    }

    private static ReviewProperties bind(Map<String, Object> source) {
        MutablePropertySources sources = new MutablePropertySources();
        sources.addLast(new MapPropertySource("test", source));
        return new Binder(ConfigurationPropertySources.from(sources))
                .bind("review", Bindable.of(ReviewProperties.class))
                .orElseThrow(() -> new IllegalStateException("review properties did not bind"));
    }
}
