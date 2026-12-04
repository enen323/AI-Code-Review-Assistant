package com.ai.code.review.trigger;

import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ReviewTaskEvent;
import com.ai.code.review.contract.TriggerEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tests for the GitLab merge-request webhook controller.
 */
class GitLabMergeRequestControllerTest {

    private static final String SECRET = "test_webhook_secret";

    private MockMvc mockMvc;
    private ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        eventPublisher = mock(ApplicationEventPublisher.class);
        GitLabMergeRequestController controller = new GitLabMergeRequestController(eventPublisher, SECRET);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void missingTokenHeaderReturns400() throws Exception {
        mockMvc.perform(post("/webhook/gitlab/mr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload("open", 123L, "group/project", 42, "top-sha", "attr-sha")))
                .andExpect(status().isBadRequest());

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void wrongTokenReturns401() throws Exception {
        mockMvc.perform(post("/webhook/gitlab/mr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Token", "wrong-token")
                        .content(payload("open", 123L, "group/project", 42, "top-sha", "attr-sha")))
                .andExpect(status().isUnauthorized());

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void blankConfiguredSecretRejectsEvenBlankToken() throws Exception {
        ApplicationEventPublisher blankPublisher = mock(ApplicationEventPublisher.class);
        GitLabMergeRequestController controller =
                new GitLabMergeRequestController(blankPublisher, "");
        MockMvc blankSecretMockMvc = MockMvcBuilders.standaloneSetup(controller).build();

        blankSecretMockMvc.perform(post("/webhook/gitlab/mr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Token", "")
                        .content(payload("open", 123L, "group/project", 42, "top-sha", "attr-sha")))
                .andExpect(status().isUnauthorized());

        verify(blankPublisher, never()).publishEvent(any());
    }

    @Test
    void openActionPublishesEventAndReturns202() throws Exception {
        mockMvc.perform(post("/webhook/gitlab/mr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Token", SECRET)
                        .content(payload("open", 123L, "group/project", 42, "top-sha", "attr-sha")))
                .andExpect(status().isAccepted());

        ReviewTask task = capturePublishedTask();
        assertEquals("gitlab", task.provider());
        assertEquals("123", task.repositoryId());
        assertEquals("group/project", task.repositoryPath());
        assertEquals(42, task.mergeRequestId());
        assertEquals("Feat: x", task.title());
        assertEquals("desc", task.description());
        assertEquals("feature/x", task.sourceBranch());
        assertEquals("main", task.targetBranch());
        assertEquals("top-sha", task.sourceSha());
        assertNull(task.targetSha());
        assertEquals(TriggerEvent.GITLAB_MR_OPEN, task.triggerEvent());
    }

    @Test
    void updateActionPublishesUpdateTrigger() throws Exception {
        mockMvc.perform(post("/webhook/gitlab/mr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Token", SECRET)
                        .content(payload("update", 123L, "group/project", 42, "top-sha", "attr-sha")))
                .andExpect(status().isAccepted());

        assertEquals(TriggerEvent.GITLAB_MR_UPDATE, capturePublishedTask().triggerEvent());
    }

    @Test
    void reopenActionPublishesReopenTrigger() throws Exception {
        mockMvc.perform(post("/webhook/gitlab/mr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Token", SECRET)
                        .content(payload("reopen", 123L, "group/project", 42, "top-sha", "attr-sha")))
                .andExpect(status().isAccepted());

        assertEquals(TriggerEvent.GITLAB_MR_REOPEN, capturePublishedTask().triggerEvent());
    }

    @Test
    void ignoredActionReturns204AndPublishesNothing() throws Exception {
        mockMvc.perform(post("/webhook/gitlab/mr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Token", SECRET)
                        .content(payload("close", 123L, "group/project", 42, "top-sha", "attr-sha")))
                .andExpect(status().isNoContent());

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void malformedJsonReturns400() throws Exception {
        mockMvc.perform(post("/webhook/gitlab/mr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Token", SECRET)
                        .content("this is not json"))
                .andExpect(status().isBadRequest());

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void blankJsonReturns400() throws Exception {
        mockMvc.perform(post("/webhook/gitlab/mr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Token", SECRET)
                        .content("   "))
                .andExpect(status().isBadRequest());

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void nonMergeRequestEventReturns400() throws Exception {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("object_kind", "push");
        root.put("project", Map.of("id", 123L, "path_with_namespace", "group/project"));

        mockMvc.perform(post("/webhook/gitlab/mr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Token", SECRET)
                        .content(objectMapper.writeValueAsString(root)))
                .andExpect(status().isBadRequest());

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void missingProjectIdReturns400AndPublishesNothing() throws Exception {
        mockMvc.perform(post("/webhook/gitlab/mr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Token", SECRET)
                        .content(payload("open", null, "group/project", 42, "top-sha", "attr-sha")))
                .andExpect(status().isBadRequest());

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void missingIidReturns400AndPublishesNothing() throws Exception {
        mockMvc.perform(post("/webhook/gitlab/mr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Token", SECRET)
                        .content(payload("open", 123L, "group/project", 0, "top-sha", "attr-sha")))
                .andExpect(status().isBadRequest());

        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void sourceShaFallsBackToObjectAttributesLastCommit() throws Exception {
        mockMvc.perform(post("/webhook/gitlab/mr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Gitlab-Token", SECRET)
                        .content(payload("open", 123L, "group/project", 42, null, "attr-sha")))
                .andExpect(status().isAccepted());

        assertEquals("attr-sha", capturePublishedTask().sourceSha());
    }

    private ReviewTask capturePublishedTask() {
        ArgumentCaptor<ReviewTaskEvent> captor = ArgumentCaptor.forClass(ReviewTaskEvent.class);
        verify(eventPublisher).publishEvent(captor.capture());
        return captor.getValue().getReviewTask();
    }

    private String payload(String action, Long projectId, String path, int iid,
                           String topLevelSha, String objectAttributesSha) throws Exception {
        Map<String, Object> objectAttributes = new LinkedHashMap<>();
        if (iid > 0) {
            objectAttributes.put("iid", iid);
        }
        objectAttributes.put("action", action);
        objectAttributes.put("title", "Feat: x");
        objectAttributes.put("description", "desc");
        objectAttributes.put("source_branch", "feature/x");
        objectAttributes.put("target_branch", "main");
        if (objectAttributesSha != null) {
            objectAttributes.put("last_commit", Map.of("id", objectAttributesSha));
        }

        Map<String, Object> project = new LinkedHashMap<>();
        if (projectId != null) {
            project.put("id", projectId);
        }
        project.put("path_with_namespace", path);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("object_kind", "merge_request");
        root.put("project", project);
        root.put("object_attributes", objectAttributes);
        if (topLevelSha != null) {
            root.put("last_commit", Map.of("id", topLevelSha));
        }
        return objectMapper.writeValueAsString(root);
    }
}
