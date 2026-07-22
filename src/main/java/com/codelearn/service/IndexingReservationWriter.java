package com.codelearn.service;

import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.repository.RepositoryRepository;
import java.time.OffsetDateTime;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * DB-only "reserve this repository for indexing" step (design doc
 * week4-generation-async.md §2.c/§4.i): get-or-create the {@link Repository} row by
 * identifier, reject if it is already {@code INDEXING} (duplicate-trigger guard, R4),
 * otherwise flip it to {@code INDEXING} and persist. No network call — kept in its own
 * bean (not inlined into {@link IndexingTriggerService}) for the same self-invocation
 * reason {@code FileIndexWriter} is separate from {@code IndexingService}: only a
 * proxied, externally-called method actually goes through Spring's {@code @Transactional}
 * interceptor.
 *
 * <p><b>Residual race window (accepted, design R4):</b> two near-simultaneous callers for
 * a repository identifier that does not yet exist can both read "not present" before
 * either commits, both create+save a {@code PENDING→INDEXING} row, and collide on the
 * {@code repository.identifier} unique constraint — the loser gets a
 * {@code DataIntegrityViolationException} out of THIS method, not a clean
 * {@link DuplicateIndexingException}. That is still accepted here (no DB locking added —
 * design R4 rejects a full distributed lock as over-engineering for single-user v0); the
 * caller, {@link IndexingTriggerService#startIndexing}, translates it into a
 * {@link DuplicateIndexingException} so the REST layer still sees a clean 409 rather than
 * a raw 500 (see that class's Javadoc for why the translation has to live there and not
 * here). For an *existing* repository, both callers can likewise see "not INDEXING" and
 * both proceed, at worst causing a duplicate indexing run (not data corruption).
 */
@Service
public class IndexingReservationWriter {

    private final RepositoryRepository repositoryRepository;

    public IndexingReservationWriter(RepositoryRepository repositoryRepository) {
        this.repositoryRepository = repositoryRepository;
    }

    @Transactional
    public Repository reserve(String identifier) {
        Repository repository = repositoryRepository.findByIdentifier(identifier)
                .orElseGet(() -> new Repository(identifier, RepositoryStatus.PENDING));
        if (repository.getStatus() == RepositoryStatus.INDEXING) {
            throw new DuplicateIndexingException(
                    "Repository '" + identifier + "' is already being indexed");
        }
        repository.setStatus(RepositoryStatus.INDEXING);
        // Week 6 (design doc week6-indexing-status.md §②A): clear any previous FAILED
        // run's reason on every new reindex attempt, so a stale message never survives
        // into a run that goes on to succeed (or fails for a different reason).
        repository.setErrorMessage(null);
        // Indexing UX slice (design doc indexing-ux-elapsed.md §②B): record when THIS run
        // was reserved -- reset on every reservation (including reindex) so it always
        // reflects "this run's start", not "the first ever run".
        repository.setIndexingStartedAt(OffsetDateTime.now());
        return repositoryRepository.save(repository);
    }
}
