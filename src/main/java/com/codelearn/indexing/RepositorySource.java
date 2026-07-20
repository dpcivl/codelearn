package com.codelearn.indexing;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Abstracts "where the repository's files live on local disk" so the rest of the
 * indexing pipeline only ever deals with a single local directory, regardless of
 * whether it came from an existing local path or a freshly cloned git repository.
 */
public interface RepositorySource {

    /**
     * Resolves (and, for remote sources, materializes) a local directory containing
     * the repository's files. May be called only once per pipeline run.
     */
    Path resolveLocalDirectory() throws IOException;

    /**
     * Cleans up any resources created by {@link #resolveLocalDirectory()} (e.g. a
     * temporary clone directory). No raw source is meant to survive past the end of
     * an indexing run. Safe to call even if resolveLocalDirectory() was never called
     * or failed.
     */
    default void cleanup() {
        // no-op by default (e.g. local paths own nothing to clean up)
    }
}
