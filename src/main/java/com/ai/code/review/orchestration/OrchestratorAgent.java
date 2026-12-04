package com.ai.code.review.orchestration;

import com.ai.code.review.agent.ReviewResultValidator;
import com.ai.code.review.agent.ValidationResult;
import com.ai.code.review.contract.AgentExecutionStatus;
import com.ai.code.review.contract.OrchestrationResult;
import com.ai.code.review.contract.ReviewAgent;
import com.ai.code.review.contract.ReviewInput;
import com.ai.code.review.contract.ReviewResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Central orchestrator for multi-agent code review.
 *
 * Dispatches every agent in parallel on virtual threads, validates each
 * returned finding through the shared {@link ReviewResultValidator}, and
 * isolates per-agent failures into a {@link AgentExecutionStatus}. It never
 * throws out of {@link #orchestrate(ReviewInput, List)} and never turns a
 * failure into a synthetic finding.
 */
@Service
public class OrchestratorAgent {

    private static final Logger log = LoggerFactory.getLogger(OrchestratorAgent.class);
    private static final String SUCCESS = "SUCCESS";
    private static final String FAILED = "FAILED";

    private final ReviewResultValidator validator = new ReviewResultValidator();

    /**
     * Orchestrates a multi-agent review by dispatching each agent in parallel.
     *
     * @param input  context plus normalized static analysis
     * @param agents the review agents to invoke
     * @return validated findings plus one status per agent
     */
    public OrchestrationResult orchestrate(ReviewInput input, List<ReviewAgent> agents) {
        if (input == null || input.context() == null) {
            log.warn("ReviewInput is null, returning empty orchestration result");
            return new OrchestrationResult(List.of(), List.of());
        }
        if (agents == null || agents.isEmpty()) {
            log.warn("No agents provided for orchestration");
            return new OrchestrationResult(List.of(), List.of());
        }

        List<AgentOutcome> outcomes = new ArrayList<>(agents.size());
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<AgentOutcome>> futures = new ArrayList<>(agents.size());
            for (int index = 0; index < agents.size(); index++) {
                final int agentIndex = index;
                futures.add(executor.submit(() -> runAgent(agents.get(agentIndex), input, agentIndex)));
            }

            for (int index = 0; index < futures.size(); index++) {
                try {
                    outcomes.add(futures.get(index).get());
                } catch (Exception e) {
                    log.warn("Agent task interrupted or failed: {}", e.getMessage());
                    outcomes.add(failed("agent@" + index, e.getMessage()));
                }
            }
        }

        List<ReviewResult> results = new ArrayList<>();
        List<AgentExecutionStatus> statuses = new ArrayList<>(outcomes.size());
        for (AgentOutcome outcome : outcomes) {
            results.addAll(outcome.results());
            statuses.add(outcome.status());
        }

        log.info("Orchestration complete: {} agents produced {} results, {} failed",
                statuses.size(), results.size(), failedCount(statuses));
        return new OrchestrationResult(List.copyOf(results), List.copyOf(statuses));
    }

    private AgentOutcome runAgent(ReviewAgent agent, ReviewInput input, int index) {
        String agentId = "agent@" + index;
        try {
            agentId = agent.getAgentType();
            log.debug("Starting agent: {}", agentId);
            List<ReviewResult> rawResults = agent.review(input);
            if (rawResults == null) {
                return failed(agentId, "agent returned null results");
            }

            List<ReviewResult> accepted = new ArrayList<>(rawResults.size());
            int rejected = 0;
            for (ReviewResult result : rawResults) {
                ValidationResult validation = validator.validate(result, input.context().changedFiles());
                if (validation.valid()) {
                    accepted.add(validation.normalized());
                } else {
                    rejected++;
                    log.warn("Agent {} produced an invalid finding, dropped: {}",
                            agentId, validation.rejectionReason());
                }
            }

            String diagnostic = accepted.size() + " findings";
            if (rejected > 0) {
                diagnostic += "; " + rejected + " rejected";
            }
            return new AgentOutcome(
                    new AgentExecutionStatus(agentId, SUCCESS, diagnostic),
                    List.copyOf(accepted));
        } catch (Exception e) {
            log.error("Agent {} failed during review: {}", agentId, e.getMessage(), e);
            return failed(agentId, e.getMessage());
        }
    }

    private static AgentOutcome failed(String agentId, String message) {
        return new AgentOutcome(
                new AgentExecutionStatus(agentId, FAILED, message),
                List.of());
    }

    private static long failedCount(List<AgentExecutionStatus> statuses) {
        return statuses.stream().filter(status -> FAILED.equals(status.status())).count();
    }

    private record AgentOutcome(AgentExecutionStatus status, List<ReviewResult> results) {
    }
}
