package com.ai.code.review.orchestration;

import com.ai.code.review.contract.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Tests for OrchestratorAgent verifying parallel execution, centralized
 * validation, and per-agent failure isolation.
 */
class OrchestratorAgentTest {

    private static final String FILE_PATH = "src/main/java/com/example/Service.java";

    private OrchestratorAgent orchestrator;
    private ReviewInput input;

    @BeforeEach
    void setUp() {
        orchestrator = new OrchestratorAgent();
        String content = lines(20);
        ChangedFile file = new ChangedFile(
                FILE_PATH, FILE_PATH, ChangeType.MODIFIED, 1, 1, "diff", content, content, false);
        CodeContext context = new CodeContext(
                "pr-1", List.of(file), List.of(), null, null, null, null, false, List.of());
        input = new ReviewInput(context,
                new StaticAnalysisReport(ToolExecutionStatus.SUCCESS, List.of(), List.of(), Duration.ZERO));
    }

    @Test
    void testOrchestrateCollectsAllAgentResultsAndStatuses() {
        ReviewAgent agent1 = mock(ReviewAgent.class);
        ReviewAgent agent2 = mock(ReviewAgent.class);
        when(agent1.getAgentType()).thenReturn("agent1");
        when(agent1.review(input)).thenReturn(List.of(result("agent1", 10, 20)));
        when(agent2.getAgentType()).thenReturn("agent2");
        when(agent2.review(input)).thenReturn(List.of(result("agent2", 5, 15)));

        OrchestrationResult orchestration = orchestrator.orchestrate(input, List.of(agent1, agent2));

        assertEquals(2, orchestration.results().size());
        assertEquals(2, orchestration.statuses().size());
        assertTrue(orchestration.statuses().stream()
                .allMatch(status -> "SUCCESS".equals(status.status())));
        verify(agent1).review(input);
        verify(agent2).review(input);
    }

    @Test
    void testFailingAgentIsIsolatedWithFailedStatus() {
        ReviewAgent agent1 = mock(ReviewAgent.class);
        ReviewAgent agent2 = mock(ReviewAgent.class);
        when(agent1.getAgentType()).thenReturn("agent1");
        when(agent1.review(input)).thenThrow(new RuntimeException("Agent 1 boom"));
        when(agent2.getAgentType()).thenReturn("agent2");
        when(agent2.review(input)).thenReturn(List.of(result("agent2", 1, 2)));

        OrchestrationResult orchestration = orchestrator.orchestrate(input, List.of(agent1, agent2));

        assertEquals(1, orchestration.results().size());
        assertEquals("agent2", orchestration.results().getFirst().agentId());

        AgentExecutionStatus failed = statusFor(orchestration, "agent1");
        assertEquals("FAILED", failed.status());
        assertTrue(failed.diagnostic().contains("Agent 1 boom"));

        AgentExecutionStatus succeeded = statusFor(orchestration, "agent2");
        assertEquals("SUCCESS", succeeded.status());
    }

    @Test
    void testAllAgentsFailingReturnsNoResultsAndFailedStatuses() {
        ReviewAgent agent1 = mock(ReviewAgent.class);
        ReviewAgent agent2 = mock(ReviewAgent.class);
        when(agent1.getAgentType()).thenReturn("agent1");
        when(agent1.review(input)).thenThrow(new RuntimeException("Agent 1 failed"));
        when(agent2.getAgentType()).thenReturn("agent2");
        when(agent2.review(input)).thenThrow(new RuntimeException("Agent 2 failed"));

        OrchestrationResult orchestration = orchestrator.orchestrate(input, List.of(agent1, agent2));

        assertTrue(orchestration.results().isEmpty());
        assertEquals(2, orchestration.statuses().size());
        assertTrue(orchestration.statuses().stream()
                .allMatch(status -> "FAILED".equals(status.status())));
    }

    @Test
    void testNullAgentResultsBecomeFailedStatus() {
        ReviewAgent agent1 = mock(ReviewAgent.class);
        ReviewAgent agent2 = mock(ReviewAgent.class);
        when(agent1.getAgentType()).thenReturn("agent1");
        when(agent1.review(input)).thenReturn(null);
        when(agent2.getAgentType()).thenReturn("agent2");
        when(agent2.review(input)).thenReturn(List.of(result("agent2", 1, 2)));

        OrchestrationResult orchestration = orchestrator.orchestrate(input, List.of(agent1, agent2));

        assertEquals(1, orchestration.results().size());
        assertEquals("FAILED", statusFor(orchestration, "agent1").status());
    }

    @Test
    void testInvalidResultFromAgentIsRejectedByOrchestrator() {
        ReviewAgent agent = mock(ReviewAgent.class);
        when(agent.getAgentType()).thenReturn("rogue");
        when(agent.review(input)).thenReturn(List.of(result("rogue", 1, 999)));

        OrchestrationResult orchestration = orchestrator.orchestrate(input, List.of(agent));

        assertTrue(orchestration.results().isEmpty());
        AgentExecutionStatus status = statusFor(orchestration, "rogue");
        assertEquals("SUCCESS", status.status());
        assertTrue(status.diagnostic().contains("rejected"));
    }

    @Test
    void testNullInputReturnsEmptyResult() {
        ReviewAgent agent = mock(ReviewAgent.class);

        OrchestrationResult orchestration = orchestrator.orchestrate(null, List.of(agent));

        assertTrue(orchestration.results().isEmpty());
        assertTrue(orchestration.statuses().isEmpty());
        verifyNoInteractions(agent);
    }

    @Test
    void testEmptyAgentListReturnsEmptyResult() {
        OrchestrationResult orchestration = orchestrator.orchestrate(input, List.of());

        assertTrue(orchestration.results().isEmpty());
        assertTrue(orchestration.statuses().isEmpty());
    }

    @Test
    void testNullAgentListReturnsEmptyResult() {
        OrchestrationResult orchestration = orchestrator.orchestrate(input, null);

        assertTrue(orchestration.results().isEmpty());
        assertTrue(orchestration.statuses().isEmpty());
    }

    @Test
    void testParallelExecution() throws Exception {
        ReviewAgent slowAgent1 = mock(ReviewAgent.class);
        ReviewAgent slowAgent2 = mock(ReviewAgent.class);
        when(slowAgent1.getAgentType()).thenReturn("agent1");
        when(slowAgent1.review(input)).thenAnswer(invocation -> {
            Thread.sleep(200);
            return List.of(result("agent1", 1, 2));
        });
        when(slowAgent2.getAgentType()).thenReturn("agent2");
        when(slowAgent2.review(input)).thenAnswer(invocation -> {
            Thread.sleep(200);
            return List.of(result("agent2", 3, 4));
        });

        long start = System.currentTimeMillis();
        OrchestrationResult orchestration = orchestrator.orchestrate(input, List.of(slowAgent1, slowAgent2));
        long duration = System.currentTimeMillis() - start;

        assertEquals(2, orchestration.results().size());
        assertTrue(duration < 300, "Execution took " + duration + "ms, expected <300ms for parallel execution");
    }

    @Test
    void testThrowingAgentTypeStillYieldsOneStatus() {
        ReviewAgent agent = mock(ReviewAgent.class);
        when(agent.getAgentType()).thenThrow(new IllegalStateException("no type"));

        OrchestrationResult orchestration = orchestrator.orchestrate(input, List.of(agent));

        assertEquals(1, orchestration.statuses().size());
        AgentExecutionStatus status = orchestration.statuses().getFirst();
        assertEquals("agent@0", status.agentId());
        assertEquals("FAILED", status.status());
        assertTrue(status.diagnostic().contains("no type"));
        verify(agent, never()).review(any());
    }

    @Test
    void testAgentTaskThatEscapesAsErrorStillYieldsOneStatus() {
        ReviewAgent agent = mock(ReviewAgent.class);
        when(agent.getAgentType()).thenReturn("explosive");
        when(agent.review(input)).thenThrow(new AssertionError("boom"));

        OrchestrationResult orchestration = orchestrator.orchestrate(input, List.of(agent));

        assertEquals(1, orchestration.statuses().size());
        assertEquals("FAILED", orchestration.statuses().getFirst().status());
    }

    private static AgentExecutionStatus statusFor(OrchestrationResult orchestration, String agentId) {
        return orchestration.statuses().stream()
                .filter(status -> agentId.equals(status.agentId()))
                .findFirst()
                .orElseThrow();
    }

    private static ReviewResult result(String agentId, int start, int end) {
        return new ReviewResult(agentId, ReviewSeverity.MAJOR, "test", FILE_PATH,
                PositionType.NEW, 0, 0, start, end, "title", "description", "suggestion");
    }

    private static String lines(int count) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(i -> "line " + i)
                .collect(Collectors.joining("\n"));
    }
}
