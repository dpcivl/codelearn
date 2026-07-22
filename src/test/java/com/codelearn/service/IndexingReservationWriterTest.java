package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.repository.RepositoryRepository;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * DB-only tests for the get-or-create + duplicate-trigger guard (design doc
 * week4-generation-async.md §2.c/§4.i, R4). No LLM client involved at all -- this class
 * never touches SummarizationClient/VoyageEmbeddingClient/HierarchicalSummaryClient, so
 * unlike IndexingServiceTest it does not even need to @MockBean them (Spring wires the
 * real -- but never-invoked -- beans, which is fine since nothing here calls them).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class IndexingReservationWriterTest {

    @Autowired
    private IndexingReservationWriter reservationWriter;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Test
    void reservingANewIdentifierCreatesItInIndexingStatus() {
        String identifier = "reservation-new-" + System.nanoTime();

        Repository reserved = reservationWriter.reserve(identifier);

        assertThat(reserved.getId()).isNotNull();
        assertThat(reserved.getStatus()).isEqualTo(RepositoryStatus.INDEXING);
        Repository persisted = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(persisted.getStatus()).isEqualTo(RepositoryStatus.INDEXING);
    }

    @Test
    void reservingAnExistingNonIndexingRepositoryFlipsItToIndexing() {
        String identifier = "reservation-existing-" + System.nanoTime();
        repositoryRepository.save(new Repository(identifier, RepositoryStatus.READY));

        Repository reserved = reservationWriter.reserve(identifier);

        assertThat(reserved.getStatus()).isEqualTo(RepositoryStatus.INDEXING);
    }

    @Test
    void reservingAFailedRepositoryAlsoFlipsItToIndexingAllowingRetry() {
        String identifier = "reservation-failed-" + System.nanoTime();
        repositoryRepository.save(new Repository(identifier, RepositoryStatus.FAILED));

        Repository reserved = reservationWriter.reserve(identifier);

        assertThat(reserved.getStatus()).isEqualTo(RepositoryStatus.INDEXING);
    }

    @Test
    void reservingAFailedRepositoryClearsItsPreviousErrorMessage() {
        // Week 6 (design doc week6-indexing-status.md §②A): a fresh reindex attempt must
        // not leave a stale FAILED reason visible while it is running.
        String identifier = "reservation-clears-error-" + System.nanoTime();
        Repository failed = new Repository(identifier, RepositoryStatus.FAILED);
        failed.setErrorMessage("Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)");
        repositoryRepository.save(failed);

        Repository reserved = reservationWriter.reserve(identifier);

        assertThat(reserved.getErrorMessage()).isNull();
        Repository persisted = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(persisted.getErrorMessage()).isNull();
    }

    // --- Indexing UX slice (design doc indexing-ux-elapsed.md §②B) ---

    @Test
    void reservingANewIdentifierRecordsIndexingStartedAt() {
        String identifier = "reservation-started-new-" + System.nanoTime();
        OffsetDateTime before = OffsetDateTime.now();

        Repository reserved = reservationWriter.reserve(identifier);

        assertThat(reserved.getIndexingStartedAt()).isNotNull();
        assertThat(reserved.getIndexingStartedAt()).isAfterOrEqualTo(before);
        Repository persisted = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(persisted.getIndexingStartedAt()).isNotNull();
    }

    @Test
    void reservingAnExistingRepositoryAgainRefreshesIndexingStartedAt() throws InterruptedException {
        String identifier = "reservation-started-refresh-" + System.nanoTime();
        repositoryRepository.save(new Repository(identifier, RepositoryStatus.READY));

        Repository firstReservation = reservationWriter.reserve(identifier);
        OffsetDateTime firstStartedAt = firstReservation.getIndexingStartedAt();
        assertThat(firstStartedAt).isNotNull();

        // Flip back to a re-reservable status (INDEXING itself would be rejected as a
        // duplicate) and reserve again -- simulates a reindex after the first run finished.
        firstReservation.setStatus(RepositoryStatus.READY);
        repositoryRepository.save(firstReservation);
        Thread.sleep(5); // ensure a strictly later timestamp even at low clock resolution

        Repository secondReservation = reservationWriter.reserve(identifier);

        assertThat(secondReservation.getIndexingStartedAt()).isNotNull();
        assertThat(secondReservation.getIndexingStartedAt()).isAfter(firstStartedAt);
    }

    @Test
    void reservingAnAlreadyIndexingRepositoryThrowsDuplicateIndexingException() {
        String identifier = "reservation-dup-" + System.nanoTime();
        reservationWriter.reserve(identifier); // first reservation succeeds, now INDEXING

        assertThatThrownBy(() -> reservationWriter.reserve(identifier))
                .isInstanceOf(DuplicateIndexingException.class)
                .hasMessageContaining(identifier);

        // The guard must not have mutated anything further -- still exactly one row, still INDEXING.
        Repository persisted = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(persisted.getStatus()).isEqualTo(RepositoryStatus.INDEXING);
    }

    // --- Gap-closing test added by qa-tester (Week 4 audit) ---

    /**
     * Genuine two-thread race (not the sequential "second call while the first is still
     * in flight" pattern {@code IndexingTriggerServiceIntegrationTest} already covers) for
     * a **brand-new** identifier that neither thread has seen yet -- the exact TOCTOU
     * window {@link IndexingReservationWriter}'s own Javadoc documents as an accepted
     * residual risk (design R4): both threads' {@code findByIdentifier} can read "not
     * present" before either commits (no {@code SELECT ... FOR UPDATE}, no
     * {@code @Version} optimistic lock on {@link Repository}), so both attempt a
     * get-or-create + insert.
     *
     * <p>This does not assert a single fixed outcome, because the design doc itself is
     * explicit that there isn't one: with {@code GenerationType.IDENTITY}, Hibernate must
     * INSERT immediately on {@code save()} (id generation cannot be deferred to flush), so
     * the loser fails the moment it tries to insert a second row with the same
     * {@code identifier} -- but WHICH exception type surfaces (a clean
     * {@link DuplicateIndexingException} if the loser's own {@code findByIdentifier} read
     * happens to observe the winner's already-committed row, or a raw
     * {@link DataIntegrityViolationException} straight from the unique-constraint
     * collision if it does not) is itself racy. What must always hold, and is asserted
     * here: (a) exactly one thread ends up with a successful {@code INDEXING} reservation,
     * (b) the other thread does not silently succeed too (it always throws), and (c) the
     * database is left with exactly one row for the identifier, never two.
     *
     * <p><b>Bugfix note:</b> this method (the raw writer) still legitimately surfaces
     * either exception type -- that is unchanged and still accepted (design R4). The fix
     * for the 500-leak lives one level up, in {@code IndexingTriggerService.startIndexing},
     * which now catches {@link DataIntegrityViolationException} from its call to this
     * method and translates it into {@link DuplicateIndexingException}. See
     * {@code IndexingTriggerServiceIntegrationTest
     * .concurrentStartIndexingForABrandNewIdentifierRejectsTheLoserWithDuplicateIndexingExceptionNeverARawIntegrityViolation}
     * for the regression test that proves the translation, and both classes' Javadocs for
     * why the translation has to live at that seam rather than here.
     */
    @Test
    void concurrentReservationsForABrandNewIdentifierLeaveExactlyOneWinnerNeverTwoLiveRows() throws Exception {
        String identifier = "reservation-race-" + System.nanoTime();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        try {
            Callable<Object> race = () -> {
                barrier.await(5, TimeUnit.SECONDS); // line both threads up to call reserve() as close to simultaneously as possible
                return reservationWriter.reserve(identifier);
            };
            Future<Object> first = executor.submit(race);
            Future<Object> second = executor.submit(race);

            Object firstOutcome = outcomeOf(first);
            Object secondOutcome = outcomeOf(second);

            List<Object> outcomes = List.of(firstOutcome, secondOutcome);
            long successCount = outcomes.stream().filter(o -> o instanceof Repository).count();
            long failureCount = outcomes.stream().filter(o -> o instanceof Throwable).count();

            // (a) + (b): never zero winners, never two silent winners.
            assertThat(successCount).isEqualTo(1);
            assertThat(failureCount).isEqualTo(1);
            Object failure = outcomes.stream().filter(o -> o instanceof Throwable).findFirst().orElseThrow();
            assertThat(failure)
                    .isInstanceOfAny(DuplicateIndexingException.class, DataIntegrityViolationException.class);

            // (c): the database itself never ends up with two rows for this identifier,
            // regardless of which exception type the loser saw.
            Repository persisted = repositoryRepository.findByIdentifier(identifier).orElseThrow();
            assertThat(persisted.getStatus()).isEqualTo(RepositoryStatus.INDEXING);
        } finally {
            executor.shutdownNow();
        }
    }

    private static Object outcomeOf(Future<Object> future) throws InterruptedException {
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            return e.getCause();
        } catch (java.util.concurrent.TimeoutException e) {
            throw new AssertionError("reserve() race did not complete in time", e);
        }
    }
}
