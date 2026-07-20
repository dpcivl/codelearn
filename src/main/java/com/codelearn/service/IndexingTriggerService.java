package com.codelearn.service;

import com.codelearn.domain.Repository;
import com.codelearn.indexing.RepositorySource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * Orchestrates "trigger a background indexing run" (design doc
 * week4-generation-async.md §2.c/§4.i): reserve the repository (short, committed
 * transaction), then dispatch the actual pipeline onto the async thread pool. Not itself
 * {@code @Transactional} — it is plain orchestration over two other beans.
 *
 * <p>The ordering here is the key correctness property: {@link IndexingReservationWriter}
 * is called (and its transaction committed — Spring's transactional proxy blocks until
 * commit before returning control to the caller) <i>before</i>
 * {@link AsyncIndexingRunner#runAsync} is dispatched. That prevents the background thread
 * from racing to read a not-yet-committed {@code INDEXING} row.
 *
 * <p><b>Unique-constraint race translation (bugfix, see IndexingReservationWriter's
 * Javadoc "residual race window"):</b> two near-simultaneous callers reserving the SAME
 * not-yet-existing identifier can both pass {@code reserve()}'s in-transaction
 * {@code findByIdentifier} check and both attempt to insert a row — the loser collides on
 * the {@code repository.identifier} unique constraint and {@code reserve()} throws
 * {@link DataIntegrityViolationException} instead of the clean
 * {@link DuplicateIndexingException} the "already INDEXING" branch produces. That
 * exception is caught here, deliberately outside {@code reserve()}'s own
 * {@code @Transactional} boundary — {@code reserve()} is a separate proxied bean, so the
 * violation only surfaces to its caller once that method unwinds (Hibernate's IDENTITY
 * strategy inserts immediately on {@code save()}, but Spring's exception translation and
 * the transactional proxy's rollback-and-rethrow both still happen on the way out of
 * {@code reserve()}, not inside a try/catch placed within it). Re-thrown as
 * {@link DuplicateIndexingException} so both race outcomes map to the same 409 at the REST
 * layer ({@code web.ApiExceptionHandler}) — this only recognizes the duplicate-trigger
 * case; it does not swallow other integrity violations, which are not expected from this
 * single-column insert and would indicate a different bug.
 */
@Service
public class IndexingTriggerService {

    private final IndexingReservationWriter reservationWriter;
    private final AsyncIndexingRunner asyncIndexingRunner;

    public IndexingTriggerService(IndexingReservationWriter reservationWriter,
                                   AsyncIndexingRunner asyncIndexingRunner) {
        this.reservationWriter = reservationWriter;
        this.asyncIndexingRunner = asyncIndexingRunner;
    }

    public Repository startIndexing(String identifier, RepositorySource source) {
        Repository reserved = reserve(identifier);
        asyncIndexingRunner.runAsync(reserved, identifier, source);
        return reserved;
    }

    private Repository reserve(String identifier) {
        try {
            return reservationWriter.reserve(identifier);
        } catch (DataIntegrityViolationException e) {
            throw new DuplicateIndexingException(
                    "Repository '" + identifier + "' is already being indexed");
        }
    }
}
