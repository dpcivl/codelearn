package com.codelearn.indexing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Objects;

/**
 * Repository source backed by a shallow (--depth 1) clone of a public git URL, shelled
 * out to the system `git` binary via ProcessBuilder (no new dependency; JGit was
 * rejected in the design). The clone lives in a temp directory that is always removed
 * in cleanup() so no source ever survives on disk past the indexing run.
 */
public final class GitCloneSource implements RepositorySource {

    private final String repositoryUrl;
    private Path clonedDirectory;

    public GitCloneSource(String repositoryUrl) {
        this.repositoryUrl = Objects.requireNonNull(repositoryUrl, "repositoryUrl");
    }

    @Override
    public Path resolveLocalDirectory() throws IOException {
        Path tempDir = Files.createTempDirectory("codelearn-clone-");
        ProcessBuilder processBuilder = new ProcessBuilder(
                "git", "clone", "--depth", "1", repositoryUrl, tempDir.toString());
        processBuilder.redirectErrorStream(true);
        Process process;
        try {
            process = processBuilder.start();
        } catch (IOException e) {
            deleteRecursively(tempDir);
            throw e;
        }

        String output;
        try {
            output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exitCode = process.waitFor();
            if (exitCode != 0) {
                deleteRecursively(tempDir);
                throw new IOException("git clone failed (exit " + exitCode + ") for " + repositoryUrl
                        + ": " + output.strip());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            deleteRecursively(tempDir);
            throw new IOException("git clone interrupted for " + repositoryUrl, e);
        }

        this.clonedDirectory = tempDir;
        return tempDir;
    }

    @Override
    public void cleanup() {
        if (clonedDirectory != null) {
            deleteRecursively(clonedDirectory);
            clonedDirectory = null;
        }
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException | UncheckedIOException e) {
            // Best-effort cleanup; do not fail the pipeline over a leftover temp dir.
        }
    }

    /**
     * {@code repository.identifier} for a git-URL source: {@code owner/repo}, parsed from
     * common HTTPS/SSH URL shapes (trailing ".git" stripped).
     */
    public static String identifierFor(String url) {
        String cleaned = url.trim();
        if (cleaned.endsWith(".git")) {
            cleaned = cleaned.substring(0, cleaned.length() - 4);
        }
        while (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        String[] parts = cleaned.split("[/:]");
        if (parts.length < 2) {
            return cleaned;
        }
        String repo = parts[parts.length - 1];
        String owner = parts[parts.length - 2];
        return owner + "/" + repo;
    }
}
