package com.codelearn.service;

/**
 * Thrown when a {@code sourceType=LOCAL} request arrives while
 * {@code codelearn.local-source.enabled=false} (design doc week5-deployment.md §0 — the
 * default in {@code application-prod.yml}). Mapped to a 403 response by
 * {@code web.ApiExceptionHandler}. Lives in {@code service}, not {@code web}, for the
 * same reason {@link RepositoryNotFoundException} does: it is thrown from
 * {@code web.RequestValidation}, a class that is allowed to depend on {@code service},
 * not the reverse.
 */
public class LocalSourceDisabledException extends RuntimeException {

    public LocalSourceDisabledException() {
        super("LOCAL source is disabled on this instance; use sourceType=GIT instead");
    }
}
