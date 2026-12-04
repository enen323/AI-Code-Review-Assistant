package com.ai.code.review;

import com.ai.code.review.application.ReviewApplicationService;
import com.ai.code.review.contract.CommentPublicationStore;
import com.ai.code.review.contract.ReviewEventStore;
import com.ai.code.review.trigger.GitLabMergeRequestController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Boots the real application context without PostgreSQL and without an AI
 * credential: the datasource, JPA, and Flyway auto-configurations are excluded
 * and the JDBC-backed ports are mocked. A broken bean graph fails this test.
 */
@SpringBootTest(properties = {
    "spring.autoconfigure.exclude="
        + "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration,"
        + "org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration,"
        + "org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration,"
        + "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration",
    "spring.ai.openai.base-url=http://localhost:8080",
    "spring.ai.openai.api-key=test-key"
})
class AiCodeReviewAssistantApplicationTests {

    @Autowired
    private ApplicationContext applicationContext;

    @MockBean
    private JdbcTemplate jdbcTemplate;

    @MockBean
    private ReviewEventStore reviewEventStore;

    @MockBean
    private CommentPublicationStore commentPublicationStore;

    @Test
    void contextLoadsWithoutDatabaseOrAiCredentials() {
        assertNotNull(applicationContext.getBean(ReviewApplicationService.class));
        assertNotNull(applicationContext.getBean(GitLabMergeRequestController.class));
        assertNotNull(applicationContext.getBean(JdbcTemplate.class));
    }
}
