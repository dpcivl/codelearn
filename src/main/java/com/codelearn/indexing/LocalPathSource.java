package com.codelearn.indexing;

import java.nio.file.Path;
import java.util.Objects;

/** Repository source backed by a directory that already exists on local disk. */
public final class LocalPathSource implements RepositorySource {

    private final Path directory;

    public LocalPathSource(Path directory) {
        this.directory = Objects.requireNonNull(directory, "directory");
    }

    @Override
    public Path resolveLocalDirectory() {
        return directory;
    }

    /** {@code repository.identifier} for a local-path source: {@code local:<absolute normalized path>}. */
    public static String identifierFor(Path directory) {
        return "local:" + directory.toAbsolutePath().normalize();
    }
}
