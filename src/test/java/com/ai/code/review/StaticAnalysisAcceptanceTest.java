package com.ai.code.review;

import com.ai.code.review.agent.PromptContext;
import com.ai.code.review.agent.StaticFindingSelector;
import com.ai.code.review.agent.codestyle.CodeStyleAgent;
import com.ai.code.review.agent.security.SecurityAgent;
import com.ai.code.review.aggregation.ResultAggregator;
import com.ai.code.review.application.ReviewApplicationService;
import com.ai.code.review.application.ReviewExecutionResult;
import com.ai.code.review.context.ContextBuilder;
import com.ai.code.review.context.ReviewLimits;
import com.ai.code.review.context.SourceWorkspaceService;
import com.ai.code.review.contract.BuildSystem;
import com.ai.code.review.contract.ChangeType;
import com.ai.code.review.contract.ChangedFile;
import com.ai.code.review.contract.CodeContext;
import com.ai.code.review.contract.CommentPublicationStore;
import com.ai.code.review.contract.LineComment;
import com.ai.code.review.contract.MergeRequestMetadata;
import com.ai.code.review.contract.PublishedComment;
import com.ai.code.review.contract.ReviewEventStore;
import com.ai.code.review.contract.ReviewInput;
import com.ai.code.review.contract.ReviewResult;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ReviewTaskEvent;
import com.ai.code.review.contract.ScmClient;
import com.ai.code.review.contract.SourceWorkspace;
import com.ai.code.review.contract.StaticAnalysisReport;
import com.ai.code.review.contract.ToolExecutionResult;
import com.ai.code.review.contract.ToolExecutionStatus;
import com.ai.code.review.contract.ToolFinding;
import com.ai.code.review.contract.TriggerEvent;
import com.ai.code.review.memory.FalsePositiveFilter;
import com.ai.code.review.memory.MemoryService;
import com.ai.code.review.orchestration.OrchestratorAgent;
import com.ai.code.review.report.ReportGenerator;
import com.ai.code.review.report.ScmCommentPublisher;
import com.ai.code.review.tool.DockerSandbox;
import com.ai.code.review.tool.MavenStaticAnalysisRunner;
import com.ai.code.review.tool.SandboxResult;
import com.ai.code.review.tool.StaticAnalysisService;
import com.ai.code.review.tool.ToolLimits;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * F-07 acceptance without Docker: fixtures in the real SpotBugs and Checkstyle XML
 * output shape are parsed by the production parsers into normalized
 * {@link ToolFinding}s, injected into the matching agent prompt, and published as
 * summary markdown plus line comments.
 *
 * <p>The container is faked (this environment has no sandbox image), so only the
 * {@code docker run} step is simulated; everything after the tool's XML output is
 * the real code path. Real report bytes only come from the container run in
 * {@code StaticAnalysisSandboxIT}, which CI requires.</p>
 *
 * <p>Lives in the root package because it spans tool, agent, orchestration, and
 * application; the module dependency table forbids that from inside {@code tool}.</p>
 */
class StaticAnalysisAcceptanceTest {

    private static final PromptContext PROMPT_CONTEXT =
            new PromptContext(PromptContext.DEFAULT_MAX_CONTEXT_CHARS);

    private static final String FILE_PATH = "src/main/java/com/example/App.java";
    private static final String SPOTBUGS_RULE = "DM_DEFAULT_ENCODING";
    private static final int SPOTBUGS_LINE = 8;
    private static final String CHECKSTYLE_RULE =
            "com.puppycrawl.tools.checkstyle.checks.javadoc.MissingJavadocMethodCheck";
    private static final int CHECKSTYLE_LINE = 5;

    private static final String REPOSITORY_ID = "123";
    private static final int MERGE_REQUEST_ID = 42;
    private static final String SOURCE_SHA = "source-sha";
    private static final String TARGET_SHA = "target-sha";

    private static final ToolLimits LIMITS = new ToolLimits(
            Duration.ofMinutes(5), Duration.ofMinutes(5), "sandbox:test",
            null, 512L * 1024 * 1024, 1.0, 64);

    @TempDir
    Path workspaceRoot;

    @Test
    void realToolReportsBecomeNormalizedFindings() {
        ToolExecutionResult result = analyzeWithFakeSandbox();

        assertEquals(ToolExecutionStatus.SUCCESS, result.status(), result.diagnostics().toString());
        assertEquals(2, result.findings().size(), result.findings().toString());

        ToolFinding spotBugs = finding(result, "spotbugs");
        assertEquals(SPOTBUGS_RULE, spotBugs.ruleId());
        assertEquals(FILE_PATH, spotBugs.filePath(), "container paths must become repository paths");
        assertEquals(SPOTBUGS_LINE, spotBugs.lineStart());
        assertEquals("SECURITY", spotBugs.category());

        ToolFinding checkstyle = finding(result, "checkstyle");
        assertEquals(CHECKSTYLE_RULE, checkstyle.ruleId());
        assertEquals(FILE_PATH, checkstyle.filePath());
        assertEquals(CHECKSTYLE_LINE, checkstyle.lineStart());
        assertEquals("STYLE", checkstyle.category());
    }

    @Test
    void eachToolFindingReachesTheMatchingAgentPrompt() {
        ToolExecutionResult result = analyzeWithFakeSandbox();
        ReviewInput input = new ReviewInput(codeContext(), staticAnalysis(result));

        List<String> securityPrompts = new ArrayList<>();
        new SecurityAgent(capturingChatClient(securityPrompts), new StaticFindingSelector(50), PROMPT_CONTEXT).review(input);
        List<String> codeStylePrompts = new ArrayList<>();
        new CodeStyleAgent(capturingChatClient(codeStylePrompts), new StaticFindingSelector(50), PROMPT_CONTEXT).review(input);

        assertEquals(1, securityPrompts.size());
        String securityPrompt = securityPrompts.getFirst();
        assertTrue(securityPrompt.contains("SpotBugs"), securityPrompt);
        assertTrue(securityPrompt.contains(SPOTBUGS_RULE), securityPrompt);
        assertTrue(securityPrompt.contains(FILE_PATH + ":" + SPOTBUGS_LINE), securityPrompt);
        assertFalse(securityPrompt.contains(CHECKSTYLE_RULE),
                "Checkstyle findings belong to the code-style agent only");

        assertEquals(1, codeStylePrompts.size());
        String codeStylePrompt = codeStylePrompts.getFirst();
        assertTrue(codeStylePrompt.contains("Checkstyle"), codeStylePrompt);
        assertTrue(codeStylePrompt.contains(CHECKSTYLE_RULE), codeStylePrompt);
        assertTrue(codeStylePrompt.contains(FILE_PATH + ":" + CHECKSTYLE_LINE), codeStylePrompt);
        assertFalse(codeStylePrompt.contains(SPOTBUGS_RULE),
                "SpotBugs findings belong to the security agent only");
    }

    @Test
    void realFindingsReachThePublishedMarkdownAndLineComments() {
        ToolExecutionResult toolResult = analyzeWithFakeSandbox();

        ScmClient scmClient = mock(ScmClient.class);
        when(scmClient.getMergeRequest(REPOSITORY_ID, MERGE_REQUEST_ID)).thenReturn(metadata());
        when(scmClient.findCommentByMarker(anyString(), anyInt(), anyString())).thenReturn(Optional.empty());
        when(scmClient.publishSummaryComment(anyString(), anyInt(), anyString(), any(), anyString()))
                .thenReturn(11L);
        when(scmClient.publishLineComment(anyString(), anyInt(), any(), anyString()))
                .thenAnswer(invocation -> new PublishedComment(
                        REPOSITORY_ID, MERGE_REQUEST_ID, SOURCE_SHA,
                        invocation.getArgument(3), "line", "discussion", "note-1"));

        ReviewEventStore reviewEventStore = mock(ReviewEventStore.class);
        when(reviewEventStore.claim(anyString(), anyInt(), anyString(), any())).thenReturn(true);
        CommentPublicationStore publicationStore = mock(CommentPublicationStore.class);
        when(publicationStore.findPublished(anyString(), anyInt(), anyString())).thenReturn(List.of());

        ContextBuilder contextBuilder = mock(ContextBuilder.class);
        when(contextBuilder.build(any())).thenReturn(codeContext());
        FakeSandbox sandbox = fakeSandbox();
        ReviewApplicationService service = new ReviewApplicationService(
                scmClient, reviewEventStore, contextBuilder,
                new SourceWorkspaceService(scmClient, ReviewLimits.defaults()),
                new StaticAnalysisService(sandbox, new MavenStaticAnalysisRunner(sandbox, LIMITS)),
                new OrchestratorAgent(),
                List.of(),
                new FalsePositiveFilter(mock(MemoryService.class)),
                new ResultAggregator(),
                new ReportGenerator(),
                new ScmCommentPublisher(scmClient, new ReportGenerator(), publicationStore));

        ReviewExecutionResult execution = service.handle(new ReviewTaskEvent(new ReviewTask(
                "gitlab", REPOSITORY_ID, "group/project", MERGE_REQUEST_ID,
                "Title", "Description", "feature", "main", SOURCE_SHA, null,
                TriggerEvent.GITLAB_MR_UPDATE)));

        List<ReviewResult> published =
                execution.report() == null ? List.of() : execution.report().results();
        assertEquals(2, published.size(), execution.diagnostics().toString());
        assertPublishedToolResults(published);

        ArgumentCaptor<String> summaryBody = ArgumentCaptor.forClass(String.class);
        verify(scmClient).publishSummaryComment(anyString(), anyInt(), summaryBody.capture(),
                any(), anyString());
        String markdown = summaryBody.getValue();
        assertTrue(markdown.contains(FILE_PATH), markdown);
        assertTrue(markdown.contains("| " + SPOTBUGS_LINE + " |"), markdown);
        assertTrue(markdown.contains("| " + CHECKSTYLE_LINE + " |"), markdown);
        assertTrue(markdown.contains("Found reliance on default encoding"), markdown);
        assertTrue(markdown.contains("Missing a Javadoc comment"), markdown);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<LineComment> comments = ArgumentCaptor.forClass(LineComment.class);
        verify(scmClient, times(2)).publishLineComment(anyString(), anyInt(), comments.capture(),
                anyString());
        assertLineComment(comments.getAllValues(), SPOTBUGS_RULE, SPOTBUGS_LINE);
        assertLineComment(comments.getAllValues(), CHECKSTYLE_RULE, CHECKSTYLE_LINE);
    }

    private void assertPublishedToolResults(List<ReviewResult> published) {
        ReviewResult spotBugs = published.stream()
                .filter(result -> "spotbugs".equals(result.agentId())).findFirst().orElseThrow();
        assertEquals(SPOTBUGS_RULE, spotBugs.title(), "the rule id is the published finding title");
        assertEquals(FILE_PATH, spotBugs.filePath());
        assertEquals(SPOTBUGS_LINE, spotBugs.newLineStart());

        ReviewResult checkstyle = published.stream()
                .filter(result -> "checkstyle".equals(result.agentId())).findFirst().orElseThrow();
        assertEquals(CHECKSTYLE_RULE, checkstyle.title());
        assertEquals(FILE_PATH, checkstyle.filePath());
        assertEquals(CHECKSTYLE_LINE, checkstyle.newLineStart());
    }

    private void assertLineComment(List<LineComment> comments, String ruleId, int line) {
        LineComment comment = comments.stream()
                .filter(candidate -> candidate.body().contains(ruleId))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no line comment carries rule id " + ruleId
                        + ": " + comments));
        assertEquals(FILE_PATH, comment.filePath(), "the comment is anchored on the finding's file");
        assertEquals(line, comment.newLine(), "the comment is anchored on the finding's line");
    }

    private ToolExecutionResult analyzeWithFakeSandbox() {
        writeWorkspace();
        FakeSandbox sandbox = fakeSandbox();
        return new StaticAnalysisService(sandbox, new MavenStaticAnalysisRunner(sandbox, LIMITS))
                .analyze(new SourceWorkspace(workspaceRoot, SOURCE_SHA, TARGET_SHA,
                        BuildSystem.MAVEN, List.of("pom.xml", FILE_PATH)));
    }

    private void writeWorkspace() {
        writeFile(workspaceRoot.resolve("pom.xml"), "<project/>");
        writeFile(workspaceRoot.resolve(FILE_PATH), "class App {}\n");
    }

    private CodeContext codeContext() {
        ChangedFile changedFile = new ChangedFile(FILE_PATH, FILE_PATH, ChangeType.MODIFIED,
                1, 0, "diff", "class App {}\n", "class App {}\n", false);
        SourceWorkspace workspace = new SourceWorkspace(workspaceRoot, SOURCE_SHA, TARGET_SHA,
                BuildSystem.MAVEN, List.of("pom.xml", FILE_PATH));
        return new CodeContext("group/project#" + MERGE_REQUEST_ID, List.of(changedFile),
                List.of(), List.of(), List.of(), null, workspace, true, List.of());
    }

    private MergeRequestMetadata metadata() {
        return new MergeRequestMetadata("gitlab", REPOSITORY_ID, "group/project", MERGE_REQUEST_ID,
                "Title", "Description", "feature", "main", SOURCE_SHA, TARGET_SHA);
    }

    private static StaticAnalysisReport staticAnalysis(ToolExecutionResult result) {
        return new StaticAnalysisReport(result.status(), result.findings(), result.diagnostics(),
                result.duration());
    }

    private static ToolFinding finding(ToolExecutionResult result, String tool) {
        return result.findings().stream().filter(f -> f.tool().equals(tool)).findFirst()
                .orElseThrow(() -> new AssertionError("no " + tool + " finding: " + result.findings()));
    }

    /** Mock ChatClient chain that records the user prompt text of every agent call. */
    @SuppressWarnings("unchecked")
    private static ChatClient capturingChatClient(List<String> prompts) {
        ChatClient chatClient = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.CallResponseSpec callSpec = mock(ChatClient.CallResponseSpec.class);
        ChatClient.PromptSystemSpec systemSpec = mock(ChatClient.PromptSystemSpec.class);
        ChatClient.PromptUserSpec userSpec = mock(ChatClient.PromptUserSpec.class);

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(any(Consumer.class))).thenAnswer(invocation -> {
            ((Consumer<ChatClient.PromptSystemSpec>) invocation.getArgument(0)).accept(systemSpec);
            return requestSpec;
        });
        when(requestSpec.user(any(Consumer.class))).thenAnswer(invocation -> {
            ((Consumer<ChatClient.PromptUserSpec>) invocation.getArgument(0)).accept(userSpec);
            return requestSpec;
        });
        when(systemSpec.text(anyString())).thenReturn(systemSpec);
        when(userSpec.text(anyString())).thenAnswer(invocation -> {
            prompts.add(invocation.getArgument(0));
            return userSpec;
        });
        when(requestSpec.call()).thenReturn(callSpec);
        when(callSpec.content()).thenReturn("{\"results\": []}");
        return chatClient;
    }

    private static void writeFile(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new IllegalStateException("failed to write test fixture " + file, e);
        }
    }

    private static FakeSandbox fakeSandbox() {
        return new FakeSandbox();
    }

    /**
     * Answers the sandbox commands with the XML the real plugins write: the same
     * report paths and bytes, so the production parsers run unchanged.
     */
    private static final class FakeSandbox extends DockerSandbox {

        private FakeSandbox() {
            super(LIMITS);
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public boolean hasImage() {
            return true;
        }

        @Override
        public SandboxResult run(Path workspaceRoot, List<String> command, Duration timeout) {
            if (command.contains("compile")) {
                return new SandboxResult(0, "", "", false);
            }
            if (command.stream().anyMatch(argument -> argument.endsWith(":spotbugs"))) {
                writeFile(workspaceRoot.resolve("target/spotbugsXml.xml"), REAL_SPOTBUGS_REPORT);
            } else {
                writeFile(workspaceRoot.resolve("target/checkstyle-result.xml"), REAL_CHECKSTYLE_REPORT);
            }
            return new SandboxResult(0, "", "", false);
        }
    }

    /** SpotBugs 4.8.6 output shape for {@code DM_DEFAULT_ENCODING} on App.java:8. */
    private static final String REAL_SPOTBUGS_REPORT = """
            <?xml version="1.0" encoding="UTF-8"?>
            <BugCollection version="4.8.6" sequence="0" timestamp="1717401600000">
              <Project projectName="fixture"></Project>
              <BugInstance type="DM_DEFAULT_ENCODING" priority="2" rank="9" abbrev="Dm">
                <ShortMessage>Found reliance on default encoding</ShortMessage>
                <LongMessage>Found reliance on default encoding in com.example.App.read(byte[]): String</LongMessage>
                <Class classname="com.example.App" primary="true">
                  <SourceLine classname="com.example.App" start="8" end="8"
                              sourcefile="App.java" sourcepath="com/example/App.java"/>
                </Class>
                <Method classname="com.example.App" name="read" signature="([B)Ljava/lang/String;"/>
                <SourceLine classname="com.example.App" primary="true" start="8" end="8"
                            sourcefile="App.java" sourcepath="com/example/App.java"/>
              </BugInstance>
            </BugCollection>
            """;

    /** Checkstyle 10.20.1 output shape for a missing-Javadoc violation on App.java:5. */
    private static final String REAL_CHECKSTYLE_REPORT = """
            <?xml version="1.0" encoding="UTF-8"?>
            <checkstyle version="10.20.1">
              <file name="/workspace/src/main/java/com/example/App.java">
                <error line="5" column="5" severity="warning" message="Missing a Javadoc comment."
                       source="com.puppycrawl.tools.checkstyle.checks.javadoc.MissingJavadocMethodCheck"/>
              </file>
            </checkstyle>
            """;
}
