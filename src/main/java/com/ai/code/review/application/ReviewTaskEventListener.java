package com.ai.code.review.application;

import com.ai.code.review.contract.ReviewEventStore;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ReviewTaskEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * Thin event adapter: dispatches a {@link ReviewTaskEvent} to the application
 * service on the bounded review executor and never throws into the event bus.
 */
@Component
public class ReviewTaskEventListener {

    private static final Logger log = LoggerFactory.getLogger(ReviewTaskEventListener.class);

    private final ReviewApplicationService service;
    private final ReviewEventStore reviewEventStore;

    public ReviewTaskEventListener(ReviewApplicationService service, ReviewEventStore reviewEventStore) {
        this.service = service;
        this.reviewEventStore = reviewEventStore;
    }

    @EventListener
    @Async("reviewTaskExecutor")
    public void onReviewTaskEvent(ReviewTaskEvent event) {
        String prId = event == null || event.getReviewTask() == null
                ? "<null>" : event.getReviewTask().prId();
        try {
            ReviewExecutionResult result = service.handle(event);
            if (result == null) {
                log.warn("Review pipeline returned no result for {}", prId);
                return;
            }
            log.info("Review pipeline finished for {}: report={}, {} agent status(es), {} diagnostic(s)",
                    prId, result.report() != null, result.agentStatuses().size(),
                    result.diagnostics().size());
            for (var status : result.agentStatuses()) {
                log.info("Agent {}: {} ({})", status.agentId(), status.status(), status.diagnostic());
            }
            for (String diagnostic : result.diagnostics()) {
                log.info("Diagnostic for {}: {}", prId, diagnostic);
            }
        } catch (Throwable e) {
            // A fatal error escapes the service's own failure handling, so release the claim here;
            // a row left IN_PROGRESS would otherwise block any retry of the same SHA.
            markFailedQuietly(event == null ? null : event.getReviewTask(), e);
            log.error("Review pipeline threw for {}: {}", prId, e.getMessage(), e);
        }
    }

    private void markFailedQuietly(ReviewTask task, Throwable cause) {
        if (task == null) {
            return;
        }
        try {
            reviewEventStore.markFailed(task.repositoryId(), task.mergeRequestId(), task.sourceSha(),
                    "review pipeline threw: " + cause);
        } catch (RuntimeException suppressed) {
            log.error("Failed to mark review failed for {}: {}", task.prId(),
                    suppressed.getMessage(), suppressed);
        }
    }
}
