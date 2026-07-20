package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codelearn.TestcontainersConfiguration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.TestPropertySource;

/**
 * Gap-closing test added by qa-tester (Week 4 audit): exercises the REAL
 * {@code indexingTaskExecutor} bean's {@link java.util.concurrent.ThreadPoolExecutor.AbortPolicy}
 * (design doc week4-generation-async.md §2.c, {@link IndexingAsyncConfig}), not just the
 * controller-level mock of {@link TaskRejectedException} that
 * {@code RepositoryControllerTest#createWhenTheAsyncPoolRejectsTheDispatchReturns503}
 * already covers -- that test proves the REST layer maps the exception correctly, but
 * never proves Spring's executor actually throws it once its pool+queue capacity is
 * exhausted. Pool sizes are shrunk to core=1/max=1/queue=0 via property override so the
 * saturation point is reached deterministically with exactly one blocked task, instead of
 * needing many concurrent submissions against the (much larger) production defaults.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = {
        "codelearn.indexing.async.core-pool-size=1",
        "codelearn.indexing.async.max-pool-size=1",
        "codelearn.indexing.async.queue-capacity=0"
})
class IndexingAsyncConfigSaturationTest {

    @Autowired
    @Qualifier(IndexingAsyncConfig.INDEXING_TASK_EXECUTOR)
    private ThreadPoolTaskExecutor indexingTaskExecutor;

    @Test
    void rejectsANewSubmissionOnceCorePlusQueueCapacityIsFullyOccupied() throws InterruptedException {
        CountDownLatch firstTaskStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstTask = new CountDownLatch(1);
        indexingTaskExecutor.execute(() -> {
            firstTaskStarted.countDown();
            try {
                assertThat(releaseFirstTask.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        assertThat(firstTaskStarted.await(5, TimeUnit.SECONDS)).isTrue();

        try {
            // core=1 is busy running the first task, max=1 means no second thread can be
            // spun up, and queue-capacity=0 leaves nowhere to buffer -- this submission has
            // no path to acceptance and AbortPolicy must reject it immediately (never block
            // the caller, never silently drop it).
            assertThatThrownBy(() -> indexingTaskExecutor.execute(() -> {
            })).isInstanceOf(TaskRejectedException.class);
        } finally {
            releaseFirstTask.countDown();
        }
    }
}
