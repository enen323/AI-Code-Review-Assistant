package com.ai.code.review.scm.gitlab;

import com.ai.code.review.contract.PublishedComment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the {@link com.ai.code.review.contract.CommentPublicationStore}
 * H2-backed adapter, executing the real {@code db/migration/V4__comment_publications.sql}
 * schema from the classpath.
 */
@SpringJUnitConfig(CommentPublicationRepositoryTest.TestConfig.class)
class CommentPublicationRepositoryTest {

    @Autowired
    CommentPublicationRepository repository;

    @Autowired
    JdbcTemplate jdbcTemplate;

    private static final String V4_SQL = loadSchema();

    @BeforeEach
    void resetSchema() {
        jdbcTemplate.execute("DROP ALL OBJECTS");
        jdbcTemplate.execute(V4_SQL);
    }

    @Test
    void markPublishedPersistsAllFields() {
        PublishedComment comment = new PublishedComment(
                "repo", 42, "sha-a", "security:File.java:NEW:10", "line", "disc-1", "note-1");

        repository.markPublished(comment);

        List<PublishedComment> found = repository.findPublished("repo", 42, "sha-a");
        assertEquals(1, found.size());
        assertEquals(comment, found.getFirst());
    }

    @Test
    void findPublishedIsScopedByRepositoryMergeRequestAndSha() {
        repository.markPublished(new PublishedComment(
                "repo", 42, "sha-a", "security:File.java:NEW:10", "line", "d1", "n1"));
        repository.markPublished(new PublishedComment(
                "repo", 42, "sha-b", "security:File.java:NEW:10", "line", "d2", "n2"));
        repository.markPublished(new PublishedComment(
                "other", 42, "sha-a", "security:File.java:NEW:10", "line", "d3", "n3"));
        repository.markPublished(new PublishedComment(
                "repo", 43, "sha-a", "security:File.java:NEW:10", "line", "d4", "n4"));

        List<PublishedComment> found = repository.findPublished("repo", 42, "sha-a");

        assertEquals(1, found.size());
        assertEquals("d1", found.getFirst().discussionId());
    }

    @Test
    void repeatedMarkPublishedForSameKeyUpdatesIdsInsteadOfFailing() {
        repository.markPublished(new PublishedComment(
                "repo", 42, "sha-a", "security:File.java:NEW:10", "line", "d1", "n1"));
        repository.markPublished(new PublishedComment(
                "repo", 42, "sha-a", "security:File.java:NEW:10", "file", "d2", "n2"));

        List<PublishedComment> found = repository.findPublished("repo", 42, "sha-a");
        assertEquals(1, found.size(), "the upsert must keep a single row per finding key");
        assertEquals("file", found.getFirst().kind());
        assertEquals("d2", found.getFirst().discussionId());
        assertEquals("n2", found.getFirst().noteId());
    }

    @Test
    void noRecordsYieldsEmptyList() {
        assertTrue(repository.findPublished("repo", 42, "sha-a").isEmpty());
    }

    private static String loadSchema() {
        try (InputStream in = CommentPublicationRepositoryTest.class.getClassLoader()
                .getResourceAsStream("db/migration/V4__comment_publications.sql")) {
            if (in == null) {
                throw new IllegalStateException("V4 migration not found on test classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Configuration
    static class TestConfig {

        @Bean
        DataSource dataSource() {
            DriverManagerDataSource dataSource = new DriverManagerDataSource();
            dataSource.setDriverClassName("org.h2.Driver");
            dataSource.setUrl("jdbc:h2:mem:comment_publications;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
            dataSource.setUsername("sa");
            dataSource.setPassword("");
            return dataSource;
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }

        @Bean
        CommentPublicationRepository commentPublicationRepository(JdbcTemplate jdbcTemplate) {
            return new CommentPublicationRepository(jdbcTemplate);
        }
    }
}
