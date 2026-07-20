package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.indexing.RepositorySource;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;

/**
 * Proves the actual @Async dispatch (design doc week4-generation-async.md §2.c) --
 * requires a real Spring context (the executor + async proxy are Spring machinery,
 * nothing @Async-related works when the bean is instantiated by hand). Drives the
 * assertion deterministically via a CountDownLatch (bounded await), not a fixed sleep.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class AsyncIndexingRunnerTest {

    @Autowired
    private AsyncIndexingRunner asyncIndexingRunner;

    @MockBean
    private IndexingService indexingService;

    @Test
    void runAsyncExecutesOnABackgroundThreadFromTheIndexingPool() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> executionThreadName = new AtomicReference<>();
        when(indexingService.indexRepository(anyString(), any())).thenAnswer(invocation -> {
            executionThreadName.set(Thread.currentThread().getName());
            latch.countDown();
            return new IndexingResult(0, 0, 0, 0);
        });
        String identifier = "async-thread-" + System.nanoTime();
        Repository repository = new Repository(identifier, RepositoryStatus.INDEXING);
        RepositorySource source = mock(RepositorySource.class);
        String callingThreadName = Thread.currentThread().getName();

        asyncIndexingRunner.runAsync(repository, identifier, source);

        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(executionThreadName.get()).startsWith("indexing-");
        assertThat(executionThreadName.get()).isNotEqualTo(callingThreadName);
    }

    @Test
    void runAsyncSwallowsIndexingServiceFailuresInsteadOfPropagatingThem() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        when(indexingService.indexRepository(anyString(), any())).thenAnswer(invocation -> {
            latch.countDown();
            throw new IndexingException("boom", new RuntimeException("simulated pipeline failure"));
        });
        String identifier = "async-fail-" + System.nanoTime();
        Repository repository = new Repository(identifier, RepositoryStatus.INDEXING);
        RepositorySource source = mock(RepositorySource.class);

        // The whole point of @Async here: a failure inside the pipeline must never
        // surface as a synchronous exception to this caller.
        assertThatCode(() -> asyncIndexingRunner.runAsync(repository, identifier, source))
                .doesNotThrowAnyException();
        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
    }
}
