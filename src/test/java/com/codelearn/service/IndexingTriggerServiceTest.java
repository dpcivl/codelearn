package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.indexing.RepositorySource;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * Pure unit test (no Spring context, no DB) of the orchestration ordering that makes the
 * reservation-then-dispatch design safe (design doc week4-generation-async.md §2.c/§4.i):
 * {@link IndexingReservationWriter#reserve(String)} must be called -- and its transaction
 * committed, which happens synchronously since it is called directly rather than through
 * an async proxy -- strictly before {@link AsyncIndexingRunner#runAsync} is dispatched.
 */
class IndexingTriggerServiceTest {

    @Test
    void startIndexingReservesThenDispatchesTheAsyncRunInThatOrder() {
        IndexingReservationWriter reservationWriter = mock(IndexingReservationWriter.class);
        AsyncIndexingRunner asyncIndexingRunner = mock(AsyncIndexingRunner.class);
        Repository reserved = new Repository("id-1", RepositoryStatus.INDEXING);
        when(reservationWriter.reserve("id-1")).thenReturn(reserved);
        RepositorySource source = mock(RepositorySource.class);
        IndexingTriggerService triggerService = new IndexingTriggerService(reservationWriter, asyncIndexingRunner);

        Repository result = triggerService.startIndexing("id-1", source);

        assertThat(result).isSameAs(reserved);
        InOrder inOrder = inOrder(reservationWriter, asyncIndexingRunner);
        inOrder.verify(reservationWriter).reserve("id-1");
        inOrder.verify(asyncIndexingRunner).runAsync(eq(reserved), eq("id-1"), eq(source));
    }

    @Test
    void duplicateIndexingExceptionFromReservationPropagatesWithoutDispatchingTheAsyncRun() {
        IndexingReservationWriter reservationWriter = mock(IndexingReservationWriter.class);
        AsyncIndexingRunner asyncIndexingRunner = mock(AsyncIndexingRunner.class);
        when(reservationWriter.reserve("id-2")).thenThrow(new DuplicateIndexingException("already indexing"));
        RepositorySource source = mock(RepositorySource.class);
        IndexingTriggerService triggerService = new IndexingTriggerService(reservationWriter, asyncIndexingRunner);

        assertThatThrownBy(() -> triggerService.startIndexing("id-2", source))
                .isInstanceOf(DuplicateIndexingException.class);

        // The whole point of the reserve-before-dispatch ordering: a rejected reservation
        // must never reach the async runner at all.
        verifyNoInteractions(asyncIndexingRunner);
    }
}
