package com.ai.code.review.bootstrap;

import com.ai.code.review.contract.CommentPublicationStore;
import com.ai.code.review.contract.CommentPublisher;
import com.ai.code.review.contract.ReviewEventStore;
import com.ai.code.review.memory.MemoryService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Asserts the GitHub webhook routes are gone from the P0 runtime path and that
 * {@code ScmCommentPublisher} is the only {@link CommentPublisher} bean.
 *
 * <p>Lives in {@code bootstrap} because it boots the whole application and asserts the wiring;
 * the trigger module may only depend on {@code contract}.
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
class WebhookRouteRemovalTest {

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    @Autowired
    private ApplicationContext applicationContext;

    @MockBean
    private ChatClient chatClient;

    @MockBean
    private MemoryService memoryService;

    @MockBean
    private ReviewEventStore reviewEventStore;

    @MockBean
    private CommentPublicationStore commentPublicationStore;

    @Test
    void githubWebhookRoutesAreRemovedAndGitlabRouteRemains() {
        Set<String> paths = handlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(info -> info.getDirectPaths().stream())
                .collect(Collectors.toSet());

        assertFalse(paths.contains("/webhook/pr"), "/webhook/pr must be removed");
        assertFalse(paths.contains("/webhook/push"), "/webhook/push must be removed");
        assertTrue(paths.contains("/webhook/gitlab/mr"), "/webhook/gitlab/mr must be mapped");
    }

    @Test
    void exactlyOneCommentPublisherBeanIsScmCommentPublisher() {
        Map<String, CommentPublisher> publishers = applicationContext.getBeansOfType(CommentPublisher.class);

        assertEquals(1, publishers.size(), "expected exactly one CommentPublisher bean");
        assertEquals("ScmCommentPublisher",
                publishers.values().iterator().next().getClass().getSimpleName());
    }
}
