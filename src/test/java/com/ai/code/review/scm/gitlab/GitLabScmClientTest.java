package com.ai.code.review.scm.gitlab;

import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.LineComment;
import com.ai.code.review.contract.MergeRequestMetadata;
import com.ai.code.review.contract.PositionType;
import com.ai.code.review.contract.PublishedComment;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link GitLabScmClient} against a JDK {@link HttpServer} stub.
 */
class GitLabScmClientTest {

    private static final String MR_JSON = """
            {"id":9999,"iid":42,"title":"Feat: x","description":"desc",
             "source_branch":"feature/x","target_branch":"main","sha":"merge-sha",
             "references":{"full":"group/project!42"},
             "diff_refs":{"base_sha":"base-sha","start_sha":"target-sha","head_sha":"source-sha"}}
            """;

    private HttpServer server;
    private String baseUrl;
    private GitLabScmClient client;
    private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();
    private Function<RecordedRequest, ResponseSpec> dispatcher = r -> notFound();
    private final ObjectMapper mapper = new ObjectMapper();

    record RecordedRequest(String method, String path, String rawPath, String query,
                           String body, Map<String, String> headers) {}

    record ResponseSpec(int status, String contentType, byte[] body, Map<String, List<String>> headers) {}

    @BeforeEach
    void setUp() throws Exception {
        requests.clear();
        dispatcher = r -> notFound();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        client = new GitLabScmClient(new GitLabProperties(baseUrl, "secret-token", null, null, null));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, String> headers = new HashMap<>();
        exchange.getRequestHeaders().forEach((k, v) ->
                headers.put(k.toLowerCase(Locale.ROOT), v.isEmpty() ? "" : v.get(0)));

        RecordedRequest request = new RecordedRequest(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                exchange.getRequestURI().getRawPath(),
                exchange.getRequestURI().getRawQuery(),
                body,
                headers);
        requests.add(request);

        ResponseSpec spec = dispatcher.apply(request);
        if (spec == null) {
            spec = notFound();
        }
        spec.headers().forEach((k, v) -> exchange.getResponseHeaders().put(k, v));
        exchange.getResponseHeaders().set("Content-Type", spec.contentType());
        exchange.sendResponseHeaders(spec.status(), spec.body() == null ? -1 : spec.body().length);
        if (spec.body() != null && spec.body().length > 0) {
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(spec.body());
            } catch (IOException ignored) {
                // Client may disconnect early, e.g. when an explicit size limit is hit.
            }
        } else {
            exchange.close();
        }
    }

    private ResponseSpec json(int status, String json) {
        return new ResponseSpec(status, "application/json",
                json.getBytes(StandardCharsets.UTF_8), Map.of());
    }

    private ResponseSpec notFound() {
        return json(404, "{\"message\":\"Not Found\"}");
    }

    @Test
    void getMergeRequestMapsMetadata() throws Exception {
        dispatcher = r -> json(200, MR_JSON);

        MergeRequestMetadata metadata = client.getMergeRequest("123", 42);

        assertEquals("gitlab", metadata.provider());
        assertEquals("123", metadata.repositoryId());
        assertEquals("group/project", metadata.repositoryPath());
        assertEquals(42, metadata.mergeRequestId());
        assertEquals("Feat: x", metadata.title());
        assertEquals("desc", metadata.description());
        assertEquals("feature/x", metadata.sourceBranch());
        assertEquals("main", metadata.targetBranch());
        assertEquals("source-sha", metadata.sourceSha());
        assertEquals("target-sha", metadata.targetSha());

        RecordedRequest request = requests.get(0);
        assertEquals("GET", request.method());
        assertEquals("/api/v4/projects/123/merge_requests/42", request.path());
        assertEquals("secret-token", request.headers().get("private-token"));
    }

    @Test
    void getMergeRequestFilesUsesCompareEndpointAndMapsDiffs() throws Exception {
        dispatcher = r -> json(200, """
                {"diffs":[
                  {"old_path":"src/A.java","new_path":"src/A.java","new_file":false,"deleted_file":false,"renamed_file":false,
                   "diff":"@@ -1,2 +1,3 @@\\n ctx\\n-old\\n+new1\\n+new2\\n"},
                  {"old_path":"/dev/null","new_path":"src/B.java","new_file":true,"deleted_file":false,"renamed_file":false,
                   "diff":"@@ -0,0 +1,2 @@\\n+x\\n+y\\n"},
                  {"old_path":"src/C.java","new_path":"/dev/null","new_file":false,"deleted_file":true,"renamed_file":false,
                   "diff":"@@ -1,2 +0,0 @@\\n-a\\n-b\\n"},
                  {"old_path":"src/D.java","new_path":"src/E.java","new_file":false,"deleted_file":false,"renamed_file":true,
                   "diff":"@@ -1,1 +1,1 @@\\n-x\\n+y\\n"}
                ]}
                """);

        List<ChangedFile> files = client.getMergeRequestFiles("123", 42, "source-sha", "target-sha");

        assertEquals(4, files.size());

        ChangedFile modified = files.get(0);
        assertEquals(ChangeType.MODIFIED, modified.changeType());
        assertEquals(2, modified.additions());
        assertEquals(1, modified.deletions());
        assertEquals("src/A.java", modified.oldPath());
        assertEquals("src/A.java", modified.newPath());
        assertNull(modified.oldContent());
        assertNull(modified.newContent());

        ChangedFile added = files.get(1);
        assertEquals(ChangeType.ADDED, added.changeType());
        assertEquals(2, added.additions());
        assertEquals(0, added.deletions());

        ChangedFile deleted = files.get(2);
        assertEquals(ChangeType.DELETED, deleted.changeType());
        assertEquals(0, deleted.additions());
        assertEquals(2, deleted.deletions());

        ChangedFile renamed = files.get(3);
        assertEquals(ChangeType.RENAMED, renamed.changeType());
        assertEquals("src/D.java", renamed.oldPath());
        assertEquals("src/E.java", renamed.newPath());
        assertEquals(1, renamed.additions());
        assertEquals(1, renamed.deletions());

        RecordedRequest request = requests.get(0);
        assertEquals("GET", request.method());
        assertEquals("/api/v4/projects/123/repository/compare", request.path());
        assertEquals("from=target-sha&to=source-sha", request.query());
    }

    @Test
    void getMergeRequestFilesFollowsPagination() throws Exception {
        dispatcher = r -> {
            if (r.query() == null || !r.query().contains("page=2")) {
                return new ResponseSpec(200, "application/json", """
                        {"diffs":[{"old_path":"src/A.java","new_path":"src/A.java","new_file":false,"deleted_file":false,"renamed_file":false,
                         "diff":"@@ -1,1 +1,1 @@\\n+a\\n"}]}
                        """.getBytes(StandardCharsets.UTF_8), Map.of("X-Next-Page", List.of("2")));
            }
            return json(200, """
                    {"diffs":[{"old_path":"src/B.java","new_path":"src/B.java","new_file":false,"deleted_file":false,"renamed_file":false,
                     "diff":"@@ -1,1 +1,1 @@\\n+b\\n"}]}
                    """);
        };

        List<ChangedFile> files = client.getMergeRequestFiles("123", 42, "source-sha", "target-sha");

        assertEquals(2, files.size());
        assertEquals("src/A.java", files.get(0).newPath());
        assertEquals("src/B.java", files.get(1).newPath());
        assertEquals(2, requests.size());
        assertEquals("from=target-sha&to=source-sha", requests.get(0).query());
        assertEquals("from=target-sha&to=source-sha&page=2", requests.get(1).query());
    }

    @Test
    void downloadArchiveReturnsBytes() throws Exception {
        byte[] archive = new byte[]{1, 2, 3, 4, 5};
        dispatcher = r -> new ResponseSpec(200, "application/octet-stream", archive, Map.of());

        byte[] result = client.downloadArchive("123", "source-sha");

        assertArrayEquals(archive, result);
        RecordedRequest request = requests.get(0);
        assertEquals("GET", request.method());
        assertEquals("/api/v4/projects/123/repository/archive.tar.gz", request.path());
        assertEquals("sha=source-sha", request.query());
    }

    @Test
    void downloadArchiveRejectsOversizedPayload() {
        byte[] oversized = new byte[GitLabScmClient.MAX_ARCHIVE_BYTES + 1];
        dispatcher = r -> new ResponseSpec(200, "application/octet-stream", oversized, Map.of());

        assertThrows(IllegalStateException.class, () -> client.downloadArchive("123", "source-sha"));
    }

    @Test
    void getFileContentDoubleEncodesPath() throws Exception {
        dispatcher = r -> new ResponseSpec(200, "text/plain",
                "package com.example;\n".getBytes(StandardCharsets.UTF_8), Map.of());

        String content = client.getFileContent("123", "source-sha", "src/main/java/App.java");

        assertEquals("package com.example;\n", content);
        RecordedRequest request = requests.get(0);
        assertEquals("GET", request.method());
        assertTrue(request.rawPath().contains("src%252Fmain%252Fjava%252FApp.java"), request.rawPath());
        assertEquals("ref=source-sha", request.query());
    }

    @Test
    void getFileContentRejectsOversizedPayload() {
        byte[] oversized = new byte[GitLabScmClient.MAX_FILE_CONTENT_BYTES + 1];
        dispatcher = r -> new ResponseSpec(200, "text/plain", oversized, Map.of());

        assertThrows(IllegalStateException.class,
                () -> client.getFileContent("123", "source-sha", "src/main/java/App.java"));
    }

    @Test
    void publishSummaryCommentCreatesWhenNoExistingId() throws Exception {
        dispatcher = r -> json(201, "{\"id\":999}");

        Long id = client.publishSummaryComment("123", 42, "summary body [marker]", null, "marker");

        assertEquals(999L, id);
        RecordedRequest request = requests.get(0);
        assertEquals("POST", request.method());
        assertEquals("/api/v4/projects/123/merge_requests/42/notes", request.path());
        assertEquals("summary body [marker]", parse(request.body()).path("body").asText());
    }

    @Test
    void publishSummaryCommentUpdatesWhenExistingIdPresent() throws Exception {
        dispatcher = r -> json(200, "{\"id\":999}");

        Long id = client.publishSummaryComment("123", 42, "updated body [marker]", 999L, "marker");

        assertEquals(999L, id);
        RecordedRequest request = requests.get(0);
        assertEquals("PUT", request.method());
        assertEquals("/api/v4/projects/123/merge_requests/42/notes/999", request.path());
        assertEquals("updated body [marker]", parse(request.body()).path("body").asText());
    }

    @Test
    void publishLineCommentNewLinePostsDiscussionPosition() throws Exception {
        dispatcher = r -> {
            if ("GET".equals(r.method()) && r.path().equals("/api/v4/projects/123/merge_requests/42")) {
                return json(200, MR_JSON);
            }
            if ("POST".equals(r.method()) && r.path().endsWith("/discussions")) {
                return json(201, "{\"id\":\"disc-1\",\"notes\":[{\"id\":777}]}");
            }
            return notFound();
        };

        PublishedComment published = client.publishLineComment("123", 42,
                new LineComment("src/A.java", PositionType.NEW, 0, 10, "finding"), "marker");

        assertEquals("disc-1", published.discussionId());
        assertEquals("777", published.noteId());
        assertEquals("line", published.kind());
        assertEquals(2, requests.size());
        RecordedRequest post = requests.get(1);
        assertEquals("POST", post.method());
        assertEquals("/api/v4/projects/123/merge_requests/42/discussions", post.path());

        JsonNode body = parse(post.body());
        assertTrue(body.path("body").asText().contains("<!-- marker -->"),
                "the marker must be embedded in the comment body for idempotent lookup");
        JsonNode position = body.path("position");
        assertEquals("text", position.path("position_type").asText());
        assertEquals("base-sha", position.path("base_sha").asText());
        assertEquals("target-sha", position.path("start_sha").asText());
        assertEquals("source-sha", position.path("head_sha").asText());
        assertEquals("src/A.java", position.path("old_path").asText());
        assertEquals("src/A.java", position.path("new_path").asText());
        assertEquals(10, position.path("new_line").asInt());
        assertTrue(position.path("old_line").isMissingNode());
    }

    @Test
    void publishLineCommentOldLinePostsDiscussionPosition() throws Exception {
        dispatcher = r -> {
            if ("GET".equals(r.method()) && r.path().equals("/api/v4/projects/123/merge_requests/42")) {
                return json(200, MR_JSON);
            }
            if ("POST".equals(r.method()) && r.path().endsWith("/discussions")) {
                return json(201, "{\"id\":\"disc-1\",\"notes\":[{\"id\":777}]}");
            }
            return notFound();
        };

        PublishedComment published = client.publishLineComment("123", 42,
                new LineComment("src/A.java", PositionType.OLD, 5, 0, "finding"), "marker");

        assertEquals("disc-1", published.discussionId());
        assertEquals("777", published.noteId());
        RecordedRequest post = requests.get(1);
        assertTrue(parse(post.body()).path("body").asText().contains("<!-- marker -->"));
        JsonNode position = parse(post.body()).path("position");
        assertEquals("text", position.path("position_type").asText());
        assertEquals(5, position.path("old_line").asInt());
        assertTrue(position.path("new_line").isMissingNode());
    }

    @Test
    void publishLineCommentFilePostsPlainNoteWithoutFetchingMr() throws Exception {
        dispatcher = r -> {
            if ("POST".equals(r.method()) && r.path().endsWith("/notes")) {
                return json(201, "{\"id\":888}");
            }
            return notFound();
        };

        PublishedComment published = client.publishLineComment("123", 42,
                new LineComment("src/A.java", PositionType.FILE, 0, 0, "file comment"), "marker");

        assertNull(published.discussionId());
        assertEquals("888", published.noteId());
        assertEquals("file", published.kind());
        assertEquals(1, requests.size());
        RecordedRequest post = requests.get(0);
        assertEquals("POST", post.method());
        assertEquals("/api/v4/projects/123/merge_requests/42/notes", post.path());
        JsonNode body = parse(post.body());
        assertTrue(body.path("body").asText().startsWith("file comment"));
        assertTrue(body.path("body").asText().contains("<!-- marker -->"));
        assertTrue(body.path("position").isMissingNode());
    }

    @Test
    void findCommentByMarkerFollowsPaginationAndReturnsFirstMatch() throws Exception {
        dispatcher = r -> {
            if (r.query().contains("&page=1")) {
                return new ResponseSpec(200, "application/json", """
                        [{"id":1,"body":"irrelevant note","discussion_id":"d1","position":{"head_sha":"sha-a"}}]
                        """.getBytes(StandardCharsets.UTF_8), Map.of("X-Next-Page", List.of("2")));
            }
            return json(200, """
                    [{"id":2,"body":"ignored","discussion_id":null},
                     {"id":3,"body":"finding marker here","discussion_id":"d3","position":{"head_sha":"source-sha"}}]
                    """);
        };

        Optional<PublishedComment> found = client.findCommentByMarker("123", 42, "marker");

        assertTrue(found.isPresent());
        PublishedComment comment = found.get();
        assertEquals("123", comment.repositoryId());
        assertEquals(42, comment.mergeRequestId());
        assertEquals("source-sha", comment.sourceSha());
        assertEquals("marker", comment.findingKey());
        assertEquals("line", comment.kind());
        assertEquals("d3", comment.discussionId());
        assertEquals("3", comment.noteId());

        assertEquals(2, requests.size());
        assertEquals("/api/v4/projects/123/merge_requests/42/notes", requests.get(0).path());
        assertEquals("per_page=100&page=1", requests.get(0).query());
        assertEquals("per_page=100&page=2", requests.get(1).query());
    }

    @Test
    void findCommentByMarkerFollowsUrlShapedNextPage() throws Exception {
        dispatcher = r -> {
            if (r.query().contains("&page=1")) {
                return new ResponseSpec(200, "application/json", """
                        [{"id":1,"body":"irrelevant note"}]
                        """.getBytes(StandardCharsets.UTF_8),
                        Map.of("X-Next-Page", List.of(baseUrl
                                + "/api/v4/projects/123/merge_requests/42/notes?per_page=100&page=2")));
            }
            return json(200, """
                    [{"id":3,"body":"finding marker here","discussion_id":"d3","position":{"head_sha":"source-sha"}}]
                    """);
        };

        Optional<PublishedComment> found = client.findCommentByMarker("123", 42, "marker");

        assertTrue(found.isPresent());
        assertEquals("3", found.get().noteId());
        assertEquals(2, requests.size());
        assertEquals("per_page=100&page=2", requests.get(1).query());
    }

    @Test
    void non2xxThrowsExplicitly() {
        dispatcher = r -> json(404, "{\"message\":\"Not Found\"}");

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> client.getMergeRequest("123", 42));
        assertTrue(ex.getMessage().contains("404"));
        assertTrue(ex.getMessage().contains("Not Found"));
    }

    @Test
    void markerLookupRejectsRunawayPagination() {
        dispatcher = r -> new ResponseSpec(200, "application/json",
                "[]".getBytes(StandardCharsets.UTF_8), Map.of("X-Next-Page", List.of("2")));

        assertThrows(IllegalStateException.class, () -> client.findCommentByMarker("123", 42, "marker"));
    }

    private JsonNode parse(String json) throws Exception {
        return mapper.readTree(json);
    }
}
