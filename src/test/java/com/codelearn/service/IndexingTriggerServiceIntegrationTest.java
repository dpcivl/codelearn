package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.CodeChunk;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.indexing.LocalPathSource;
import com.codelearn.indexing.RepositorySource;
import com.codelearn.llm.EmbeddingBatchResult;
import com.codelearn.llm.HierarchicalSummaryClient;
import com.codelearn.llm.SummarizationClient;
import com.codelearn.llm.SummaryResult;
import com.codelearn.llm.VoyageEmbeddingClient;
import com.codelearn.repository.RepositoryRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;

/**
 * End-to-end test of the full async trigger stack (design doc week4-generation-async.md
 * §2.c/§4.i): IndexingTriggerService -> IndexingReservationWriter -> AsyncIndexingRunner
 * -> the real (unchanged) IndexingService, against a real Postgres (Testcontainers). Only
 * the LLM clients are mocked, mirroring IndexingServiceTest's pattern -- zero real network
 * calls, zero tokens spent.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class IndexingTriggerServiceIntegrationTest {

    @Autowired
    private IndexingTriggerService indexingTriggerService;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @MockBean
    private SummarizationClient summarizationClient;

    @MockBean
    private VoyageEmbeddingClient voyageEmbeddingClient;

    @MockBean
    private HierarchicalSummaryClient hierarchicalSummaryClient;

    @BeforeEach
    void stubExternalCalls() {
        when(summarizationClient.summarizeFile(anyString(), any(), anyString()))
                .thenReturn(new SummaryResult("a short summary", "haiku-test", 10, 5));
        when(voyageEmbeddingClient.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<float[]> vectors = texts.stream().map(t -> new float[CodeChunk.EMBEDDING_DIM]).toList();
            return new EmbeddingBatchResult(vectors, "voyage-code-3-test", texts.size() * 10);
        });
        when(hierarchicalSummaryClient.summarizeModule(anyString(), anyList()))
                .thenReturn(new SummaryResult("a module summary", "haiku-test", 20, 10));
        when(hierarchicalSummaryClient.summarizeRepository(anyString(), anyList()))
                .thenReturn(new SummaryResult("a repository summary", "haiku-test", 30, 15));
    }

    @Test
    void startIndexingReturnsImmediatelyInIndexingStatusAndEventuallyReachesReady(@TempDir Path repoDir)
            throws Exception {
        Files.writeString(repoDir.resolve("One.java"), "public class One {}\n");
        String identifier = LocalPathSource.identifierFor(repoDir);

        Repository reserved = indexingTriggerService.startIndexing(identifier, new LocalPathSource(repoDir));

        // The reservation is synchronous/committed; the actual pipeline work is not --
        // this must observably be INDEXING right away, not READY.
        assertThat(reserved.getStatus()).isEqualTo(RepositoryStatus.INDEXING);

        awaitStatus(identifier, RepositoryStatus.READY);
    }

    @Test
    void secondTriggerWhileFirstIsStillIndexingIsRejectedWithDuplicateIndexingException() throws Exception {
        // A RepositorySource that blocks until released, so the first async run is
        // provably still in flight (not racing/flaky) when the second trigger arrives.
        CountDownLatch releaseLatch = new CountDownLatch(1);
        RepositorySource blockingSource = new RepositorySource() {
            @Override
            public Path resolveLocalDirectory() throws IOException {
                try {
                    boolean released = releaseLatch.await(10, TimeUnit.SECONDS);
                    if (!released) {
                        throw new IOException("test setup error: latch never released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                // Fails deliberately after release -- this test only cares about the
                // duplicate-trigger guard, not about a successful pipeline run.
                throw new IOException("blocking-source deliberately fails after release");
            }
        };
        String identifier = "trigger-dup-" + System.nanoTime();

        Repository firstReservation = indexingTriggerService.startIndexing(identifier, blockingSource);
        assertThat(firstReservation.getStatus()).isEqualTo(RepositoryStatus.INDEXING);

        assertThatThrownBy(() -> indexingTriggerService.startIndexing(identifier, blockingSource))
                .isInstanceOf(DuplicateIndexingException.class)
                .hasMessageContaining(identifier);

        releaseLatch.countDown();
        awaitStatus(identifier, RepositoryStatus.FAILED);
    }

    // --- Bugfix regression test: a brand-new-identifier race must surface a clean 409
    // (DuplicateIndexingException), never the raw DataIntegrityViolationException that
    // used to leak out of IndexingReservationWriter.reserve() as an unmapped 500. This
    // drives the race through IndexingTriggerService.startIndexing (the seam where the
    // fix lives), not IndexingReservationWriter directly -- IndexingReservationWriterTest
    // still documents that the writer's own residual DataIntegrityViolationException is
    // unchanged; this test proves its caller now translates it before it can reach the
    // REST layer (com.codelearn.web.RepositoryController calls this exact method).

    @Test
    void concurrentStartIndexingForABrandNewIdentifierRejectsTheLoserWithDuplicateIndexingExceptionNeverARawIntegrityViolation(
            @TempDir Path repoDir) throws Exception {
        Files.writeString(repoDir.resolve("One.java"), "public class One {}\n");
        String identifier = "trigger-race-" + System.nanoTime();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        try {
            Callable<Object> race = () -> {
                barrier.await(5, TimeUnit.SECONDS); // line both threads up as close to simultaneous as possible
                return indexingTriggerService.startIndexing(identifier, new LocalPathSource(repoDir));
            };
            Future<Object> first = executor.submit(race);
            Future<Object> second = executor.submit(race);

            Object firstOutcome = outcomeOf(first);
            Object secondOutcome = outcomeOf(second);

            List<Object> outcomes = List.of(firstOutcome, secondOutcome);
            long successCount = outcomes.stream().filter(o -> o instanceof Repository).count();
            long failureCount = outcomes.stream().filter(o -> o instanceof Throwable).count();
            assertThat(successCount).isEqualTo(1);
            assertThat(failureCount).isEqualTo(1);

            Object failure = outcomes.stream().filter(o -> o instanceof Throwable).findFirst().orElseThrow();
            // The whole point of the fix: the loser must see the clean, 409-mapped
            // DuplicateIndexingException -- never a raw DataIntegrityViolationException.
            assertThat(failure).isInstanceOf(DuplicateIndexingException.class);

            // The winner's dispatched pipeline still runs to completion undisturbed.
            awaitStatus(identifier, RepositoryStatus.READY);
        } finally {
            executor.shutdownNow();
        }
    }

    private static Object outcomeOf(Future<Object> future) throws InterruptedException {
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            return e.getCause();
        } catch (TimeoutException e) {
            throw new AssertionError("startIndexing race did not complete in time", e);
        }
    }

    private void awaitStatus(String identifier, RepositoryStatus expected) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (System.nanoTime() < deadlineNanos) {
            RepositoryStatus current = repositoryRepository.findByIdentifier(identifier)
                    .map(Repository::getStatus).orElse(null);
            if (current == expected) {
                return;
            }
            Thread.sleep(50);
        }
        fail("Repository '" + identifier + "' did not reach status " + expected + " in time");
    }
}
