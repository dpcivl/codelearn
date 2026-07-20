package com.codelearn.service;

import com.codelearn.domain.RepositoryStatus;

/**
 * Generation was requested for a repository that is not (yet, or no longer) in
 * {@code READY} status (design doc week4-generation-async.md §4.ii step 2/R8) — e.g. a
 * repository still {@code INDEXING}, or a previous indexing run that ended
 * {@code FAILED}. Mapped to a 409 response by {@code web.ApiExceptionHandler}, same
 * status family as {@link DuplicateIndexingException}.
 */
public class RepositoryNotReadyException extends RuntimeException {

    public RepositoryNotReadyException(Long repositoryId, RepositoryStatus status) {
        super("Repository id " + repositoryId + " is not READY (current status: " + status + ")");
    }
}
