package com.codelearn.service;

import java.util.concurrent.ThreadPoolExecutor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * Enables {@code @Async} and defines the bounded thread pool {@link AsyncIndexingRunner}
 * runs on (design doc week4-generation-async.md §2.c). The pool is deliberately small and
 * rejects (rather than queues indefinitely or blocks the calling web thread) once
 * core+max+queue capacity is exhausted — see {@link IndexingAsyncProperties}'s Javadoc for
 * why. A rejection surfaces to the caller of {@code AsyncIndexingRunner.runAsync(...)} as
 * a synchronous {@link org.springframework.core.task.TaskRejectedException} (the proxy's
 * submit-to-executor call happens on the calling thread; only the method body itself runs
 * asynchronously) — {@code web.ApiExceptionHandler} maps that to a 503 response.
 */
@Configuration
@EnableAsync
public class IndexingAsyncConfig {

    public static final String INDEXING_TASK_EXECUTOR = "indexingTaskExecutor";

    @Bean(INDEXING_TASK_EXECUTOR)
    public ThreadPoolTaskExecutor indexingTaskExecutor(IndexingAsyncProperties properties) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setThreadNamePrefix("indexing-");
        executor.setCorePoolSize(properties.getCorePoolSize());
        executor.setMaxPoolSize(properties.getMaxPoolSize());
        executor.setQueueCapacity(properties.getQueueCapacity());
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }
}
