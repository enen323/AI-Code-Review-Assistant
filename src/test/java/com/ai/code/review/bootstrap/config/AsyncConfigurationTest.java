package com.ai.code.review.bootstrap.config;

import com.ai.code.review.context.ReviewLimits;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AsyncConfigurationTest {

    /**
     * Shutdown must drain queued reviews: an abandoned claim is only retryable after
     * {@code review.claim.max-in-progress}, so a dropped task would stall the MR.
     */
    @Test
    void reviewTaskExecutorDrainsQueuedReviewsOnShutdown() {
        ThreadPoolTaskExecutor executor = new AsyncConfiguration()
                .reviewTaskExecutor(ReviewLimits.defaults());

        assertEquals(ReviewLimits.DEFAULT_MAX_CONCURRENCY, executor.getCorePoolSize());
        assertEquals(ReviewLimits.DEFAULT_MAX_CONCURRENCY, executor.getMaxPoolSize());
        assertEquals(100, executor.getQueueCapacity());
        assertEquals("review-task-", executor.getThreadNamePrefix());
        assertEquals(Boolean.TRUE, ReflectionTestUtils.getField(executor, "waitForTasksToCompleteOnShutdown"));
        assertEquals(30_000L, ReflectionTestUtils.getField(executor, "awaitTerminationMillis"));
        assertThrows(IllegalStateException.class, executor::getThreadPoolExecutor,
                "the factory method must not initialize the pool; Spring initializes it once");
    }

    @Test
    void configuredMaxConcurrencySizesThePool() {
        ReviewLimits limits = new ReviewLimits(
                1024, 10, 1024, 3, 3, 5, 100, 100, 1);

        ThreadPoolTaskExecutor executor = new AsyncConfiguration().reviewTaskExecutor(limits);

        assertEquals(1, executor.getCorePoolSize());
        assertEquals(1, executor.getMaxPoolSize());
    }
}
