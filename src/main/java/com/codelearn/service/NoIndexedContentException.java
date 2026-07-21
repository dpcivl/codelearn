package com.codelearn.service;

/**
 * Generation was requested for a repository that is {@code READY} but has zero embedded
 * code chunks (e.g. indexing finished before the embedding backfill step, or a repository
 * with no source files at all) — there is no RAG context to generate a material from
 * (design doc generation-failure-handling.md §②B, §A #1). Deliberately a distinct type
 * from {@link RepositoryNotReadyException}: the repository's {@code status} column is
 * already {@code READY}, but the finer-grained "has content to generate from" precondition
 * still fails. Mapped to a 409 response by {@code web.ApiExceptionHandler}, same status
 * family as {@link RepositoryNotReadyException} and {@link DuplicateIndexingException}
 * ("the repository resource is not currently in a state that can serve this request") —
 * see the design doc §③ item 3 for why 409 was chosen over 422.
 */
public class NoIndexedContentException extends RuntimeException {

    public NoIndexedContentException(Long repositoryId) {
        super("Repository id " + repositoryId + " has no embedded code chunks yet -- cannot generate material");
    }
}
