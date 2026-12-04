package com.ai.code.review.trigger;

import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ReviewTaskEvent;
import com.ai.code.review.contract.TriggerEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * REST controller for GitLab merge-request webhooks.
 *
 * <p>Validates the shared token in constant time, maps open/update/reopen events
 * to a {@link ReviewTask}, and publishes a {@link ReviewTaskEvent}. Non-review
 * actions are acknowledged without publishing anything.</p>
 */
@RestController
public class GitLabMergeRequestController {

    private static final Logger log = LoggerFactory.getLogger(GitLabMergeRequestController.class);

    private final ApplicationEventPublisher eventPublisher;
    private final String webhookSecret;

    public GitLabMergeRequestController(
            ApplicationEventPublisher eventPublisher,
            @Value("${gitlab.webhook-secret:}") String webhookSecret) {
        this.eventPublisher = eventPublisher;
        this.webhookSecret = webhookSecret;
    }

    @PostMapping("/webhook/gitlab/mr")
    public ResponseEntity<Void> handle(
            @RequestHeader("X-Gitlab-Token") String token,
            @RequestBody String payload) {

        if (webhookSecret == null || webhookSecret.isBlank()) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        if (!constantTimeEquals(token, webhookSecret)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }

        GitLabWebhookPayload webhookPayload;
        try {
            webhookPayload = GitLabWebhookPayload.fromJson(payload);
        } catch (Exception e) {
            log.warn("Failed to parse GitLab webhook payload: {}", e.getMessage());
            return ResponseEntity.badRequest().build();
        }

        if (!"merge_request".equals(webhookPayload.objectKind())
                || webhookPayload.objectAttributes() == null
                || webhookPayload.objectAttributes().action() == null) {
            return ResponseEntity.badRequest().build();
        }

        // Without a project id or an IID the task would carry repositoryId=null and
        // mergeRequestId=0, which can never be claimed or reviewed.
        if (webhookPayload.project() == null || webhookPayload.project().id() == null
                || webhookPayload.objectAttributes().iid() <= 0) {
            log.warn("Rejecting GitLab webhook without project.id or object_attributes.iid");
            return ResponseEntity.badRequest().build();
        }

        TriggerEvent triggerEvent = mapActionToTriggerEvent(webhookPayload.objectAttributes().action());
        if (triggerEvent == null) {
            return ResponseEntity.noContent().build();
        }

        ReviewTask task = buildReviewTask(webhookPayload, triggerEvent);
        eventPublisher.publishEvent(new ReviewTaskEvent(task));
        return ResponseEntity.accepted().build();
    }

    private TriggerEvent mapActionToTriggerEvent(String action) {
        return switch (action) {
            case "open" -> TriggerEvent.GITLAB_MR_OPEN;
            case "update" -> TriggerEvent.GITLAB_MR_UPDATE;
            case "reopen" -> TriggerEvent.GITLAB_MR_REOPEN;
            default -> null;
        };
    }

    private ReviewTask buildReviewTask(GitLabWebhookPayload payload, TriggerEvent triggerEvent) {
        GitLabWebhookPayload.Project project = payload.project();
        GitLabWebhookPayload.ObjectAttributes attributes = payload.objectAttributes();

        String repositoryId = project != null && project.id() != null
                ? String.valueOf(project.id())
                : null;
        String repositoryPath = project != null && project.pathWithNamespace() != null
                ? project.pathWithNamespace()
                : "";

        return new ReviewTask(
                "gitlab",
                repositoryId,
                repositoryPath,
                attributes.iid(),
                orEmpty(attributes.title()),
                orEmpty(attributes.description()),
                orEmpty(attributes.sourceBranch()),
                orEmpty(attributes.targetBranch()),
                resolveSourceSha(payload),
                null,
                triggerEvent
        );
    }

    private String resolveSourceSha(GitLabWebhookPayload payload) {
        if (payload.lastCommit() != null && payload.lastCommit().id() != null) {
            return payload.lastCommit().id();
        }
        GitLabWebhookPayload.ObjectAttributes attributes = payload.objectAttributes();
        if (attributes != null && attributes.lastCommit() != null && attributes.lastCommit().id() != null) {
            return attributes.lastCommit().id();
        }
        return null;
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private static boolean constantTimeEquals(String provided, String expected) {
        byte[] providedBytes = (provided == null ? "" : provided).getBytes(StandardCharsets.UTF_8);
        byte[] expectedBytes = (expected == null ? "" : expected).getBytes(StandardCharsets.UTF_8);
        int length = Math.max(providedBytes.length, expectedBytes.length);

        byte[] paddedProvided = new byte[length];
        byte[] paddedExpected = new byte[length];
        System.arraycopy(providedBytes, 0, paddedProvided, 0, providedBytes.length);
        System.arraycopy(expectedBytes, 0, paddedExpected, 0, expectedBytes.length);

        return MessageDigest.isEqual(paddedProvided, paddedExpected);
    }
}
