package com.ai.code.review.trigger;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Deserialization model for a GitLab merge-request webhook payload.
 * Contains only the fields needed to build a review task.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record GitLabWebhookPayload(
    @JsonProperty("object_kind") String objectKind,
    @JsonProperty("project") Project project,
    @JsonProperty("object_attributes") ObjectAttributes objectAttributes,
    @JsonProperty("last_commit") Commit lastCommit
) {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    public static GitLabWebhookPayload fromJson(String json) throws Exception {
        return OBJECT_MAPPER.readValue(json, GitLabWebhookPayload.class);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Project(
        @JsonProperty("id") Long id,
        @JsonProperty("path_with_namespace") String pathWithNamespace
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ObjectAttributes(
        @JsonProperty("iid") int iid,
        @JsonProperty("action") String action,
        @JsonProperty("title") String title,
        @JsonProperty("description") String description,
        @JsonProperty("source_branch") String sourceBranch,
        @JsonProperty("target_branch") String targetBranch,
        @JsonProperty("last_commit") Commit lastCommit
    ) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Commit(
        @JsonProperty("id") String id
    ) {}
}
