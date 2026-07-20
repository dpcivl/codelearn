package com.codelearn.service;

import com.codelearn.domain.Repository;
import com.codelearn.indexing.RepositorySource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/**
 * Runs the existing (unchanged) {@link IndexingService#indexRepository(String,
 * RepositorySource)} on a background thread (design doc week4-generation-async.md §2.c).
 * A separate bean from {@link IndexingTriggerService} for the same reason every other
 * {@code @Async}/{@code @Transactional} split in this codebase exists: only a method
 * invoked *through* the Spring proxy (i.e. from another bean, never via
 * {@code this.method()}) actually gets the {@code @Async} behavior.
 *
 * <p>Called only after {@link IndexingReservationWriter#reserve(String)} has already
 * committed the repository's {@code INDEXING} status (see {@link IndexingTriggerService}),
 * so {@code IndexingService}'s own internal get-or-create/status-flip is redundant but
 * harmless here — it just re-persists the same {@code INDEXING} status before doing the
 * real work.
 */
@Service
public class AsyncIndexingRunner {

    private static final Logger log = LoggerFactory.getLogger(AsyncIndexingRunner.class);

    private final IndexingService indexingService;

    public AsyncIndexingRunner(IndexingService indexingService) {
        this.indexingService = indexingService;
    }

    @Async(IndexingAsyncConfig.INDEXING_TASK_EXECUTOR)
    public void runAsync(Repository reservedRepository, String identifier, RepositorySource source) {
        try {
            indexingService.indexRepository(identifier, source);
        } catch (Exception indexingFailure) {
            // IndexingService already flips the repository to FAILED and persists that
            // before rethrowing (see IndexingService#indexRepository) -- there is no HTTP
            // response left to fail on this background thread, so logging is the only
            // remaining action. This never masks the FAILED status transition, which
            // already happened inside IndexingService before this catch runs.
            log.warn("Async indexing failed for repository id={} identifier='{}'",
                    reservedRepository.getId(), identifier, indexingFailure);
        }
    }
}
