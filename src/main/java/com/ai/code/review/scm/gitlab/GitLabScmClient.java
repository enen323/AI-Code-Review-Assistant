package com.ai.code.review.scm.gitlab;

import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.LineComment;
import com.ai.code.review.contract.MergeRequestMetadata;
import com.ai.code.review.contract.PositionType;
import com.ai.code.review.contract.PublishedComment;
import com.ai.code.review.contract.ScmClient;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.IntFunction;

/**
 * GitLab API v4 implementation of {@link ScmClient} using the JDK {@link HttpClient}.
 */
@Component
public class GitLabScmClient implements ScmClient {

    static final int MAX_ARCHIVE_BYTES = 64 * 1024 * 1024;
    static final int MAX_FILE_CONTENT_BYTES = 2 * 1024 * 1024;
    private static final int MAX_PAGES = 100;
    private static final int NOTES_PER_PAGE = 100;
    private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(30);

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient;
    private final String baseUrl;
    private final String token;
    private final Duration readTimeout;

    public GitLabScmClient(GitLabProperties properties) {
        this.baseUrl = trimTrailingSlash(properties.baseUrl());
        this.token = properties.token() == null ? "" : properties.token();
        this.readTimeout = properties.readTimeout() == null ? DEFAULT_READ_TIMEOUT : properties.readTimeout();

        Duration connectTimeout = properties.connectTimeout() == null
                ? DEFAULT_CONNECT_TIMEOUT : properties.connectTimeout();
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Override
    public MergeRequestMetadata getMergeRequest(String repositoryId, int mergeRequestId) {
        String path = "/api/v4/projects/" + encode(repositoryId) + "/merge_requests/" + mergeRequestId;
        JsonNode root = parse(sendString(GET(path)).body());

        JsonNode diffRefs = root.path("diff_refs");
        String sourceSha = diffRefs.path("head_sha").asText(null);
        if (sourceSha == null) {
            sourceSha = root.path("sha").asText(null);
        }
        String targetSha = diffRefs.path("start_sha").asText(null);

        return new MergeRequestMetadata(
                "gitlab",
                repositoryId,
                repositoryPath(root),
                mergeRequestId,
                root.path("title").asText(""),
                root.path("description").asText(""),
                root.path("source_branch").asText(""),
                root.path("target_branch").asText(""),
                sourceSha,
                targetSha
        );
    }

    @Override
    public List<ChangedFile> getMergeRequestFiles(String repositoryId, int mergeRequestId,
                                                  String sourceSha, String targetSha) {
        List<ChangedFile> files = new ArrayList<>();
        List<String> bodies = fetchPaginatedBodies(
                page -> "/api/v4/projects/" + encode(repositoryId)
                        + "/repository/compare?from=" + encode(targetSha)
                        + "&to=" + encode(sourceSha)
                        + (page == 1 ? "" : "&page=" + page));

        for (String body : bodies) {
            for (JsonNode diff : parse(body).path("diffs")) {
                files.add(mapDiff(diff));
            }
        }
        return files;
    }

    @Override
    public byte[] downloadArchive(String repositoryId, String sha) {
        String path = "/api/v4/projects/" + encode(repositoryId)
                + "/repository/archive.tar.gz?sha=" + encode(sha);
        return readBounded(sendStream(GET(path)), MAX_ARCHIVE_BYTES, "Archive");
    }

    @Override
    public String getFileContent(String repositoryId, String sha, String filePath) {
        String path = "/api/v4/projects/" + encode(repositoryId)
                + "/repository/files/" + doubleEncode(filePath) + "/raw?ref=" + encode(sha);
        byte[] content = readBounded(sendStream(GET(path)), MAX_FILE_CONTENT_BYTES, "File content");
        return new String(content, StandardCharsets.UTF_8);
    }

    /**
     * Reads a response body, aborting as soon as it grows past {@code maxBytes}; a
     * whole file buffered into a string would otherwise be unbounded.
     */
    private byte[] readBounded(HttpResponse<InputStream> response, int maxBytes, String description) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        try (InputStream in = response.body()) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IllegalStateException(
                            description + " exceeds maximum size of " + maxBytes + " bytes");
                }
                out.write(buffer, 0, read);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read " + description + " response: "
                    + e.getMessage(), e);
        }
        return out.toByteArray();
    }

    @Override
    public Long publishSummaryComment(String repositoryId, int mergeRequestId, String body,
                                      Long existingCommentId, String marker) {
        // The caller's body already contains the marker; nothing is appended here.
        String base = "/api/v4/projects/" + encode(repositoryId)
                + "/merge_requests/" + mergeRequestId + "/notes";
        HttpResponse<String> response;
        if (existingCommentId != null) {
            response = sendString(PUT(base + "/" + existingCommentId, Map.of("body", body)));
        } else {
            response = sendString(POST(base, Map.of("body", body)));
        }
        return parse(response.body()).path("id").asLong();
    }

    @Override
    public PublishedComment publishLineComment(String repositoryId, int mergeRequestId, LineComment comment,
                                               String marker) {
        String body = withMarker(comment.body(), marker);
        String notesBase = "/api/v4/projects/" + encode(repositoryId)
                + "/merge_requests/" + mergeRequestId + "/notes";

        if (comment.positionType() == PositionType.FILE) {
            JsonNode note = parse(sendString(POST(notesBase, Map.of("body", body))).body());
            return new PublishedComment(repositoryId, mergeRequestId, null, marker, "file",
                    note.path("discussion_id").asText(null), noteId(note));
        }

        DiffRefs refs = resolveDiffRefs(repositoryId, mergeRequestId);
        Map<String, Object> position = new LinkedHashMap<>();
        position.put("position_type", "text");
        position.put("base_sha", refs.baseSha());
        position.put("start_sha", refs.startSha());
        position.put("head_sha", refs.headSha());
        position.put("old_path", comment.filePath());
        position.put("new_path", comment.filePath());
        if (comment.positionType() == PositionType.NEW) {
            position.put("new_line", comment.newLine());
        } else {
            position.put("old_line", comment.oldLine());
        }

        Map<String, Object> discussion = new LinkedHashMap<>();
        discussion.put("body", body);
        discussion.put("position", position);

        String discussionsBase = "/api/v4/projects/" + encode(repositoryId)
                + "/merge_requests/" + mergeRequestId + "/discussions";
        JsonNode created = parse(sendString(POST(discussionsBase, discussion)).body());
        JsonNode notes = created.path("notes");
        String noteId = notes.isArray() && !notes.isEmpty() ? noteId(notes.get(0)) : null;
        return new PublishedComment(repositoryId, mergeRequestId, null, marker, "line",
                created.path("id").asText(null), noteId);
    }

    private static String withMarker(String body, String marker) {
        return body + "\n\n<!-- " + marker + " -->";
    }

    private static String noteId(JsonNode note) {
        JsonNode id = note.path("id");
        return id.isMissingNode() || id.isNull() ? null : String.valueOf(id.asLong());
    }

    @Override
    public Optional<PublishedComment> findCommentByMarker(String repositoryId, int mergeRequestId, String marker) {
        List<String> bodies = fetchPaginatedBodies(page -> "/api/v4/projects/" + encode(repositoryId)
                + "/merge_requests/" + mergeRequestId + "/notes?per_page=" + NOTES_PER_PAGE + "&page=" + page);

        for (String body : bodies) {
            for (JsonNode note : parse(body)) {
                if (note.path("body").asText("").contains(marker)) {
                    return Optional.of(new PublishedComment(
                            repositoryId,
                            mergeRequestId,
                            note.path("position").path("head_sha").asText(null),
                            marker,
                            "line",
                            note.path("discussion_id").asText(null),
                            String.valueOf(note.path("id").asLong())
                    ));
                }
            }
        }
        return Optional.empty();
    }

    private DiffRefs resolveDiffRefs(String repositoryId, int mergeRequestId) {
        String path = "/api/v4/projects/" + encode(repositoryId) + "/merge_requests/" + mergeRequestId;
        JsonNode root = parse(sendString(GET(path)).body());
        JsonNode diffRefs = root.path("diff_refs");
        if (!diffRefs.isMissingNode() && !diffRefs.isNull()) {
            return new DiffRefs(
                    diffRefs.path("base_sha").asText(null),
                    diffRefs.path("start_sha").asText(null),
                    diffRefs.path("head_sha").asText(null));
        }
        // GitLab omitted diff_refs: fall back to the MR head SHA as the only SHA available.
        return new DiffRefs(null, null, root.path("sha").asText(null));
    }

    private List<String> fetchPaginatedBodies(IntFunction<String> pathBuilder) {
        List<String> bodies = new ArrayList<>();
        int page = 1;
        int fetched = 0;
        while (true) {
            if (fetched >= MAX_PAGES) {
                throw new IllegalStateException("GitLab API pagination exceeded " + MAX_PAGES + " pages");
            }
            fetched++;
            HttpResponse<String> response = sendString(GET(pathBuilder.apply(page)));
            bodies.add(response.body());
            String next = response.headers().firstValue("X-Next-Page").orElse("");
            if (next.isBlank()) {
                return bodies;
            }
            page = nextPageNumber(next);
        }
    }

    private int nextPageNumber(String next) {
        // GitLab may return a bare page number ("2") or a full/relative URL.
        try {
            return Integer.parseInt(next.trim());
        } catch (NumberFormatException e) {
            return pageFromUrl(next);
        }
    }

    private int pageFromUrl(String next) {
        int queryStart = next.indexOf('?');
        if (queryStart < 0) {
            throw new IllegalStateException("Unrecognized X-Next-Page header: " + next);
        }
        for (String pair : next.substring(queryStart + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && "page".equals(pair.substring(0, eq))) {
                return Integer.parseInt(pair.substring(eq + 1));
            }
        }
        throw new IllegalStateException("X-Next-Page header has no page parameter: " + next);
    }

    private ChangedFile mapDiff(JsonNode diff) {
        String oldPath = diff.path("old_path").asText(null);
        String newPath = diff.path("new_path").asText(null);
        String diffContent = diff.path("diff").asText("");
        ChangeType changeType = changeType(diff);
        int[] counts = countDiffLines(diffContent);

        return new ChangedFile(
                oldPath,
                newPath,
                changeType,
                counts[0],
                counts[1],
                diffContent,
                null,
                null,
                false
        );
    }

    private ChangeType changeType(JsonNode diff) {
        if (diff.path("new_file").asBoolean(false)) {
            return ChangeType.ADDED;
        }
        if (diff.path("deleted_file").asBoolean(false)) {
            return ChangeType.DELETED;
        }
        if (diff.path("renamed_file").asBoolean(false)) {
            return ChangeType.RENAMED;
        }
        return ChangeType.MODIFIED;
    }

    private int[] countDiffLines(String diff) {
        int additions = 0;
        int deletions = 0;
        for (String line : diff.split("\n", -1)) {
            if (line.startsWith("+++") || line.startsWith("---")) {
                continue;
            }
            if (line.startsWith("+")) {
                additions++;
            } else if (line.startsWith("-")) {
                deletions++;
            }
        }
        return new int[]{additions, deletions};
    }

    private String repositoryPath(JsonNode root) {
        String fullReference = root.path("references").path("full").asText(null);
        if (fullReference == null) {
            return null;
        }
        int idx = fullReference.lastIndexOf('!');
        return idx >= 0 ? fullReference.substring(0, idx) : fullReference;
    }

    private HttpResponse<String> sendString(HttpRequest request) {
        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("GitLab API " + request.method() + " " + request.uri()
                        + " failed: HTTP " + response.statusCode() + " - " + snippet(response.body()));
            }
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while calling GitLab API", e);
        } catch (IOException e) {
            throw new IllegalStateException("GitLab API call failed: " + e.getMessage(), e);
        }
    }

    private HttpResponse<InputStream> sendStream(HttpRequest request) {
        try {
            HttpResponse<InputStream> response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                try (InputStream in = response.body()) {
                    throw new IllegalStateException("GitLab API " + request.method() + " " + request.uri()
                            + " failed: HTTP " + response.statusCode());
                } catch (IOException e) {
                    throw new IllegalStateException("GitLab API " + request.method() + " " + request.uri()
                            + " failed: HTTP " + response.statusCode(), e);
                }
            }
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while calling GitLab API", e);
        } catch (IOException e) {
            throw new IllegalStateException("GitLab API call failed: " + e.getMessage(), e);
        }
    }

    private HttpRequest GET(String path) {
        return newRequest(path).GET().build();
    }

    private HttpRequest POST(String path, Map<String, Object> body) {
        return newRequest(path)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(body), StandardCharsets.UTF_8))
                .build();
    }

    private HttpRequest PUT(String path, Map<String, Object> body) {
        return newRequest(path)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(writeJson(body), StandardCharsets.UTF_8))
                .build();
    }

    private HttpRequest.Builder newRequest(String path) {
        return HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .header("PRIVATE-TOKEN", token)
                .header("Accept", "application/json")
                .timeout(readTimeout);
    }

    private JsonNode parse(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to parse GitLab response: " + e.getMessage(), e);
        }
    }

    private String writeJson(Map<String, Object> body) {
        try {
            return objectMapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize request body: " + e.getMessage(), e);
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String doubleEncode(String filePath) {
        String once = encode(filePath);
        return encode(once);
    }

    private static String trimTrailingSlash(String baseUrl) {
        if (baseUrl == null) {
            return "";
        }
        return baseUrl.replaceAll("/+$", "");
    }

    private static String snippet(String body) {
        if (body == null || body.isEmpty()) {
            return "(empty body)";
        }
        return body.length() > 200 ? body.substring(0, 200) + "..." : body;
    }

    private record DiffRefs(String baseSha, String startSha, String headSha) {}
}
