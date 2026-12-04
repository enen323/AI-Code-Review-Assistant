package com.ai.code.review.application;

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

    public ReviewTaskEventListener(ReviewApplicationService service) {
        this.service = service;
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
            // Errors (e.g. StackOverflowError on a pathological diff) must not leave the
            // claimed row IN_PROGRESS, which would block any retry of the same SHA.
            log.error("Review pipeline threw for {}: {}", prId, e.getMessage(), e);
        }
    }
}
