package com.codelearn.service;

/**
 * Pipeline-level failure (e.g. the repository source could not be resolved at all).
 * Per-file failures do NOT throw this — they are caught, logged, and skipped so one
 * bad file does not fail the whole repository (design §3-8, R2/R5).
 */
public class IndexingException extends RuntimeException {

    public IndexingException(String message, Throwable cause) {
        super(message, cause);
    }
}
