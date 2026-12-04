package com.ai.code.review.bootstrap.config;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AsyncConfigurationTest {

    /**
     * Shutdown must drain queued reviews: a review claimed as IN_PROGRESS cannot be
     * claimed again for the same SHA, so a dropped task would never retry.
     */
    @Test
    void reviewTaskExecutorDrainsQueuedReviewsOnShutdown() {
        ThreadPoolTaskExecutor executor = new AsyncConfiguration().reviewTaskExecutor();

        assertEquals(2, executor.getCorePoolSize());
        assertEquals(4, executor.getMaxPoolSize());
        assertEquals(100, executor.getQueueCapacity());
        assertEquals("review-task-", executor.getThreadNamePrefix());
        assertEquals(Boolean.TRUE, ReflectionTestUtils.getField(executor, "waitForTasksToCompleteOnShutdown"));
        assertEquals(30_000L, ReflectionTestUtils.getField(executor, "awaitTerminationMillis"));
        assertThrows(IllegalStateException.class, executor::getThreadPoolExecutor,
                "the factory method must not initialize the pool; Spring initializes it once");
    }
}
