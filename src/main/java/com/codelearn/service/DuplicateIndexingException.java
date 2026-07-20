package com.codelearn.service;

/**
 * Thrown by {@link IndexingReservationWriter#reserve(String)} when the target repository
 * is already {@code INDEXING} — the duplicate-trigger guard from design doc
 * week4-generation-async.md §2.c/R4. {@code web.ApiExceptionHandler} maps this to a 409
 * response. Not a full distributed lock (design R4 explicitly accepts a residual TOCTOU
 * race window as fine for a single-user v0 tool — see that class's Javadoc).
 */
public class DuplicateIndexingException extends RuntimeException {

    public DuplicateIndexingException(String message) {
        super(message);
    }
}
