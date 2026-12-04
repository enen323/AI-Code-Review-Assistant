package com.ai.code.review.application;

import com.ai.code.review.contract.ReviewEventStore;
import com.ai.code.review.contract.ReviewTask;
import com.ai.code.review.contract.ReviewTaskEvent;
import com.ai.code.review.contract.TriggerEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link ReviewTaskEventListener}: a fatal error must release the
 * claimed review row so the same SHA can be reviewed again.
 */
class ReviewTaskEventListenerTest {

    private ReviewApplicationService service;
    private ReviewEventStore reviewEventStore;
    private ReviewTaskEventListener listener;

    @BeforeEach
    void setUp() {
        service = mock(ReviewApplicationService.class);
        reviewEventStore = mock(ReviewEventStore.class);
        listener = new ReviewTaskEventListener(service, reviewEventStore);
    }

    @Test
    void errorFromPipelineMarksClaimFailed() {
        when(service.handle(anyEvent())).thenThrow(new StackOverflowError("pathological diff"));

        listener.onReviewTaskEvent(event());

        verify(reviewEventStore).markFailed(eq("123"), eq(42), eq("source-sha"),
                org.mockito.ArgumentMatchers.startsWith("review pipeline threw"));
    }

    @Test
    void failureToMarkFailedDoesNotEscapeTheListener() {
        when(service.handle(anyEvent())).thenThrow(new StackOverflowError("pathological diff"));
        doThrow(new IllegalStateException("database down"))
                .when(reviewEventStore).markFailed(eq("123"), eq(42), eq("source-sha"), anyString());

        assertDoesNotThrow(() -> listener.onReviewTaskEvent(event()));
    }

    @Test
    void nullEventIsIgnoredWithoutTouchingTheStore() {
        listener.onReviewTaskEvent(null);

        verifyNoInteractions(reviewEventStore);
    }

    private static ReviewTaskEvent anyEvent() {
        return org.mockito.ArgumentMatchers.any();
    }

    private static ReviewTaskEvent event() {
        return new ReviewTaskEvent(new ReviewTask(
                "gitlab", "123", "group/project", 42,
                "Title", "Description", "feature/x", "main",
                "source-sha", null,
                TriggerEvent.GITLAB_MR_OPEN));
    }
}
