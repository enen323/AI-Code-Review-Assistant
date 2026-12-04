package com.ai.code.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live GitLab round-trip: a real merge-request webhook is delivered to a running
 * instance of this application, which must publish a summary comment and at least
 * one line comment to a real GitLab project.
 *
 * <p>Opt-in only: skipped unless {@code GITLAB_LIVE_TEST=true}. Required when it
 * runs: {@code GITLAB_BASE_URL}, {@code GITLAB_TOKEN},
 * {@code GITLAB_WEBHOOK_SECRET} (matching the application's webhook secret),
 * {@code GITLAB_LIVE_PROJECT} (id or path), {@code GITLAB_LIVE_MERGE_REQUEST_IID},
 * and an application started with a database and AI key at
 * {@code GITLAB_LIVE_APP_URL} (default {@code http://localhost:8080}).</p>
 *
 * <p>On success the evidence record is written to
 * {@code target/gitlab-live-evidence.txt}; only that build output is written, so an
 * operator pastes the record into {@code docs/p0-acceptance.md}. When this test skips,
 * nothing is written.</p>
 */
class GitLabLiveIT {

    private static final String MARKER_PREFIX = "ai-code-review:";
    private static final Duration POLL_INTERVAL = Duration.ofSeconds(10);
    private static final Duration DEFAULT_REVIEW_TIMEOUT = Duration.ofSeconds(900);

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    @Test
    void publishesSummaryAndLineCommentsForARealMergeRequest() throws Exception {
        Assumptions.assumeTrue("true".equals(System.getenv("GITLAB_LIVE_TEST")),
                "set GITLAB_LIVE_TEST=true to run the live GitLab round-trip");

        String baseUrl = requireEnv("GITLAB_BASE_URL");
        String token = requireEnv("GITLAB_TOKEN");
        String webhookSecret = requireEnv("GITLAB_WEBHOOK_SECRET");
        String project = requireEnv("GITLAB_LIVE_PROJECT");
        int mergeRequestIid = Integer.parseInt(requireEnv("GITLAB_LIVE_MERGE_REQUEST_IID"));
        String appUrl = System.getenv().getOrDefault("GITLAB_LIVE_APP_URL", "http://localhost:8080");
        Duration reviewTimeout = reviewTimeout();

        JsonNode mergeRequest = getJson(baseUrl, token,
                "/api/v4/projects/" + encode(project) + "/merge_requests/" + mergeRequestIid);
        String projectPath = projectPath(mergeRequest);
        String sourceSha = headSha(mergeRequest);
        String prId = projectPath + "#" + mergeRequestIid;

        // Comments may already exist for this SHA, because publishing is idempotent per SHA.
        Set<Long> notesBefore = noteIds(notes(baseUrl, token, project, mergeRequestIid));

        Instant started = Instant.now();
        postWebhook(appUrl, webhookSecret,
                webhookPayload(mergeRequest, projectPath, mergeRequestIid, sourceSha));

        JsonNode summaryNote = awaitNote(baseUrl, token, project, mergeRequestIid, reviewTimeout,
                note -> note.path("body").asText("")
                        .contains("<!-- " + MARKER_PREFIX + prId + ":summary -->"));
        JsonNode lineNote = awaitNote(baseUrl, token, project, mergeRequestIid, reviewTimeout,
                note -> note.path("body").asText("")
                        .contains("<!-- " + MARKER_PREFIX + prId + ":" + sourceSha + ":"));

        String summaryUrl = commentUrl(baseUrl, projectPath, mergeRequestIid, summaryNote);
        String lineUrl = commentUrl(baseUrl, projectPath, mergeRequestIid, lineNote);
        boolean summaryPreexisting = notesBefore.contains(summaryNote.path("id").asLong());
        boolean linePreexisting = notesBefore.contains(lineNote.path("id").asLong());
        Instant summaryUpdatedAt = noteTimestamp(summaryNote);

        assertFalse(summaryPreexisting && linePreexisting,
                "both matched comments already existed before this run started: " + summaryUrl
                        + " and " + lineUrl + " prove nothing about this run; use a merge request with"
                        + " no prior AI review, or inspect the application logs for the webhook");
        assertFalse(summaryUpdatedAt.isBefore(started),
                "the summary comment " + summaryUrl + " was last updated at " + summaryUpdatedAt
                        + ", before this run started at " + started
                        + ": this run updated and published nothing");

        List<String> evidence = new ArrayList<>(List.of(
                "project=" + projectPath,
                "merge_request_iid=" + mergeRequestIid,
                "source_sha=" + sourceSha,
                "summary_comment=" + summaryUrl,
                "line_comment=" + lineUrl,
                "summary_comment_updated_at=" + summaryUpdatedAt,
                "summary_comment_preexisting=" + summaryPreexisting,
                "line_comment_preexisting=" + linePreexisting,
                "verified_at=" + Instant.now()));
        writeEvidence(evidence);
    }

    private void postWebhook(String appUrl, String webhookSecret, String payload) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(appUrl.replaceAll("/+$", "") + "/webhook/gitlab/mr"))
                .header("Content-Type", "application/json")
                .header("X-Gitlab-Token", webhookSecret)
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response;
        try {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new AssertionError("application under test is not reachable at " + appUrl
                    + " (GITLAB_LIVE_APP_URL): " + e.getMessage(), e);
        }
        assertEquals(202, response.statusCode(),
                "webhook must be accepted: HTTP " + response.statusCode() + " " + response.body());
    }

    private String webhookPayload(JsonNode mergeRequest, String projectPath,
                                  int mergeRequestIid, String sourceSha) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("object_kind", "merge_request");
        ObjectNode project = payload.putObject("project");
        project.put("id", mergeRequest.path("project_id").asLong());
        project.put("path_with_namespace", projectPath);
        ObjectNode attributes = payload.putObject("object_attributes");
        attributes.put("iid", mergeRequestIid);
        attributes.put("action", "update");
        attributes.put("title", mergeRequest.path("title").asText(""));
        attributes.put("description", mergeRequest.path("description").asText(""));
        attributes.put("source_branch", mergeRequest.path("source_branch").asText(""));
        attributes.put("target_branch", mergeRequest.path("target_branch").asText(""));
        payload.putObject("last_commit").put("id", sourceSha);
        return payload.toString();
    }

    private JsonNode awaitNote(String baseUrl, String token, String project, int mergeRequestIid,
                               Duration reviewTimeout, Predicate<JsonNode> matcher) throws Exception {
        long deadline = System.nanoTime() + reviewTimeout.toNanos();
        List<JsonNode> observed = List.of();
        do {
            observed = notes(baseUrl, token, project, mergeRequestIid);
            for (JsonNode note : observed) {
                if (matcher.test(note)) {
                    assertFalse(note.path("body").asText("").isBlank(), "matched note has no body");
                    return note;
                }
            }
            Thread.sleep(POLL_INTERVAL.toMillis());
        } while (System.nanoTime() < deadline);
        throw new AssertionError("no matching GitLab comment within " + reviewTimeout
                + " after the webhook; " + observed.size() + " note(s) seen");
    }

    private List<JsonNode> notes(String baseUrl, String token, String project, int mergeRequestIid)
            throws Exception {
        List<JsonNode> notes = new ArrayList<>();
        String path = "/api/v4/projects/" + encode(project)
                + "/merge_requests/" + mergeRequestIid + "/notes?per_page=100";
        for (int request = 1; request <= 10; request++) {
            HttpResponse<String> response = get(baseUrl, token, path + "&page=" + request);
            for (JsonNode note : objectMapper.readTree(response.body())) {
                notes.add(note);
            }
            if (response.headers().firstValue("X-Next-Page").orElse("").isBlank()) {
                break;
            }
        }
        return notes;
    }

    private Set<Long> noteIds(List<JsonNode> notes) {
        Set<Long> ids = new HashSet<>();
        for (JsonNode note : notes) {
            ids.add(note.path("id").asLong());
        }
        return ids;
    }

    private JsonNode getJson(String baseUrl, String token, String path) throws Exception {
        return objectMapper.readTree(get(baseUrl, token, path).body());
    }

    private HttpResponse<String> get(String baseUrl, String token, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl.replaceAll("/+$", "") + path))
                .header("PRIVATE-TOKEN", token)
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();
        HttpResponse<String> response =
                httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        assertTrue(response.statusCode() >= 200 && response.statusCode() < 300,
                "GitLab API GET " + path + " failed: HTTP " + response.statusCode() + " " + response.body());
        return response;
    }

    private void writeEvidence(List<String> evidence) throws IOException {
        Path record = Path.of("target", "gitlab-live-evidence.txt");
        Files.createDirectories(record.getParent());
        Files.writeString(record, String.join("\n", evidence) + "\n");
    }

    /** The summary is updated in place on every run, so its timestamp proves this run published. */
    private static Instant noteTimestamp(JsonNode note) {
        for (String field : List.of("updated_at", "created_at")) {
            String value = note.path(field).asText("");
            if (!value.isBlank()) {
                return OffsetDateTime.parse(value).toInstant();
            }
        }
        throw new AssertionError("matched GitLab note has no updated_at/created_at: " + note);
    }

    private static Duration reviewTimeout() {
        String value = System.getenv("GITLAB_LIVE_TIMEOUT_SECONDS");
        if (value == null || value.isBlank()) {
            return DEFAULT_REVIEW_TIMEOUT;
        }
        try {
            return Duration.ofSeconds(Long.parseLong(value.trim()));
        } catch (NumberFormatException e) {
            return DEFAULT_REVIEW_TIMEOUT;
        }
    }

    private static String headSha(JsonNode mergeRequest) {
        String sha = mergeRequest.path("diff_refs").path("head_sha").asText("");
        return sha.isBlank() ? mergeRequest.path("sha").asText("") : sha;
    }

    private static String projectPath(JsonNode mergeRequest) {
        String reference = mergeRequest.path("references").path("full").asText("");
        int separator = reference.lastIndexOf('!');
        return separator < 0 ? reference : reference.substring(0, separator);
    }

    private static String commentUrl(String baseUrl, String projectPath, int mergeRequestIid, JsonNode note) {
        return baseUrl.replaceAll("/+$", "") + "/" + projectPath + "/-/merge_requests/"
                + mergeRequestIid + "#note_" + note.path("id").asLong();
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "GITLAB_LIVE_TEST=true requires " + name + " to be set for the live GitLab round-trip");
        }
        return value;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
