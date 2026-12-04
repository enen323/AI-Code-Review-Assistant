package com.ai.code.review.bootstrap.config;

import com.ai.code.review.context.ReviewLimits;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * Bounded executor for review tasks. The pool size is
 * {@code review.max-concurrency}; the queue plus {@code CallerRunsPolicy}
 * applies back-pressure instead of silently dropping a review, and shutdown
 * drains queued reviews because a claimed but unrun review cannot retry.
 */
@Configuration
public class AsyncConfiguration {

    @Bean(name = "reviewTaskExecutor")
    public ThreadPoolTaskExecutor reviewTaskExecutor(ReviewLimits limits) {
        int concurrency = Math.max(1, limits.maxConcurrency());
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(concurrency);
        executor.setMaxPoolSize(concurrency);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("review-task-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        return executor;
    }
}
