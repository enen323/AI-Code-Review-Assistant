package com.ai.code.review.scm.gitlab;

import com.ai.code.review.contract.ReviewEventState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the {@link ReviewEventStore} H2-backed adapter, executing the real
 * {@code db/migration/V3__review_event_state.sql} schema from the classpath.
 */
@SpringJUnitConfig(ReviewEventStateRepositoryTest.TestConfig.class)
class ReviewEventStateRepositoryTest {

    @Autowired
    ReviewEventStateRepository repository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    private static final String V3_SQL = loadSchema();
    private static final Duration MAX_IN_PROGRESS = Duration.ofMinutes(30);

    @BeforeEach
    void resetSchema() {
        jdbcTemplate.execute("DROP ALL OBJECTS");
        jdbcTemplate.execute(V3_SQL);
    }

    @Test
    void firstClaimSucceedsAndPersistsInProgress() {
        assertTrue(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        assertState("repo", 42, "sha-a", ReviewEventState.IN_PROGRESS);
        assertNull(summaryCommentId("repo", 42));
    }

    @Test
    void secondClaimOnExistingRowCompletesWithoutException() {
        assertTrue(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        // The second claim re-enters the upsert path for an existing row. A naive
        // INSERT + swallow would abort the surrounding transaction on PostgreSQL
        // (H2 does not reproduce this), so this guards the savepoint recovery.
        assertFalse(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        assertState("repo", 42, "sha-a", ReviewEventState.IN_PROGRESS);
    }

    @Test
    void newShaProceedsAndOverwritesPreviousClaim() {
        assertTrue(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        assertTrue(repository.claim("repo", 42, "sha-b", () -> "sha-b"));
        assertState("repo", 42, "sha-b", ReviewEventState.IN_PROGRESS);
    }

    @Test
    void failedClaimMayRetrySameSha() {
        assertTrue(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        repository.markFailed("repo", 42, "sha-a", "boom");
        assertState("repo", 42, "sha-a", ReviewEventState.FAILED);
        assertTrue(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        assertState("repo", 42, "sha-a", ReviewEventState.IN_PROGRESS);
    }

    @Test
    void succeededSameShaReturnsFalse() {
        assertTrue(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        repository.markSucceeded("repo", 42, "sha-a", 123L, "ok");
        assertFalse(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
    }

    @Test
    void freshInProgressClaimIsRejected() {
        assertTrue(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        // Well below the configured maximum: a running review must not be duplicated.
        ageClaim(42, 1);
        assertFalse(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        assertState("repo", 42, "sha-a", ReviewEventState.IN_PROGRESS);
    }

    @Test
    void abandonedInProgressClaimMayBeRetried() {
        assertTrue(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        // Crashed or killed worker: the claim is older than the maximum in-progress age.
        ageClaim(42, (int) MAX_IN_PROGRESS.toMinutes() + 1);
        assertTrue(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        assertState("repo", 42, "sha-a", ReviewEventState.IN_PROGRESS);
    }

    @Test
    void succeededSameShaIsNeverReclaimedEvenWhenOld() {
        assertTrue(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        repository.markSucceeded("repo", 42, "sha-a", 7L, "ok");
        ageClaim(42, 24 * 60);
        assertFalse(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        assertState("repo", 42, "sha-a", ReviewEventState.SUCCEEDED);
    }

    @Test
    void interleavingBClaimPreventsAFromPublishing() {
        // A claims SHA-A while the MR head is still SHA-A.
        assertTrue(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        // B pushes and claims SHA-B with the MR head now SHA-B.
        assertTrue(repository.claim("repo", 42, "sha-b", () -> "sha-b"));
        // A re-checks: the head has moved to SHA-B, so A must not publish.
        assertFalse(repository.claim("repo", 42, "sha-a", () -> "sha-b"));
        assertState("repo", 42, "sha-b", ReviewEventState.IN_PROGRESS);
    }

    @Test
    void markMethodsOnlyAffectMatchingSha() {
        assertTrue(repository.claim("repo", 42, "sha-a", () -> "sha-a"));
        repository.markSucceeded("repo", 42, "sha-a", 5L, "done");
        assertState("repo", 42, "sha-a", ReviewEventState.SUCCEEDED);
        assertEquals(5L, summaryCommentId("repo", 42));

        // A different SHA must not touch the accepted SHA row.
        repository.markFailed("repo", 42, "sha-other", "boom");
        assertState("repo", 42, "sha-a", ReviewEventState.SUCCEEDED);

        repository.markStale("repo", 42, "sha-a");
        assertState("repo", 42, "sha-a", ReviewEventState.STALE);
    }

    private void assertState(String repositoryId, int mergeRequestId, String sourceSha, ReviewEventState status) {        MapRow row = jdbcTemplate.queryForObject(
                "SELECT source_sha, status FROM review_event_state WHERE repository_id = ? AND merge_request_id = ?",
                (rs, i) -> new MapRow(rs.getString(1), rs.getString(2)),
                repositoryId, mergeRequestId);
        assertEquals(sourceSha, row.sourceSha());
        assertEquals(status.name(), row.status());
    }

    private void ageClaim(int mergeRequestId, int minutes) {
        jdbcTemplate.update(
                "UPDATE review_event_state SET updated_at = DATEADD('MINUTE', ?, NOW()) WHERE merge_request_id = ?",
                -minutes, mergeRequestId);
    }

    private Long summaryCommentId(String repositoryId, int mergeRequestId) {
        return jdbcTemplate.queryForObject(
                "SELECT summary_comment_id FROM review_event_state WHERE repository_id = ? AND merge_request_id = ?",
                Long.class, repositoryId, mergeRequestId);
    }

    private static String loadSchema() {
        try (InputStream in = ReviewEventStateRepositoryTest.class.getClassLoader()
                .getResourceAsStream("db/migration/V3__review_event_state.sql")) {
            if (in == null) {
                throw new IllegalStateException("V3 migration not found on test classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private record MapRow(String sourceSha, String status) {}

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    static class TestConfig {

        @Bean
        DataSource dataSource() {
            DriverManagerDataSource dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.h2.Driver");
            dataSource.setUrl("jdbc:h2:mem:review_event_state;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
            dataSource.setUsername("sa");
            dataSource.setPassword("");
            return dataSource;
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        ReviewEventStateRepository reviewEventStateRepository(JdbcTemplate jdbcTemplate) {
            return new ReviewEventStateRepository(jdbcTemplate, MAX_IN_PROGRESS);
        }
    }
}
