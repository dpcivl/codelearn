package com.codelearn.service;

/**
 * No {@code repository} row exists for the requested id. Mapped to a 404 response by
 * {@code web.ApiExceptionHandler}.
 *
 * <p>Lives in {@code service} (moved from {@code web} in Week 4b), not {@code web},
 * because {@code service.GenerationService} needs to throw it too (design doc
 * week4-generation-async.md §4.ii step 2) — {@code web} is allowed to depend on
 * {@code service}, not the reverse, so a web-package exception cannot be reused from a
 * service-package caller without inverting that dependency direction. Same package as
 * the already-established {@link DuplicateIndexingException}.
 */
public class RepositoryNotFoundException extends RuntimeException {

    public RepositoryNotFoundException(Long id) {
        super("No repository found with id " + id);
    }
}
