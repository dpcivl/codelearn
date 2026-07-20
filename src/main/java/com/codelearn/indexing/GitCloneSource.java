package com.codelearn.indexing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Repository source backed by a shallow (--depth 1) clone of a public git URL, shelled
 * out to the system `git` binary via ProcessBuilder (no new dependency; JGit was
 * rejected in the design). The clone lives in a temp directory that is always removed
 * in cleanup() so no source ever survives on disk past the indexing run.
 *
 * <p><b>Hardening (design doc week4-generation-async.md §0.5):</b> this class used to be
 * reachable only from tests/manual driver code; Week 4's REST API makes
 * {@code repositoryUrl} a value that arrives over the network in a POST body and is fed
 * straight into a shelled-out {@code git} process argument, so the trust boundary
 * genuinely changes here. Three defenses are added:
 * <ul>
 *   <li>a leading {@code -} in {@code repositoryUrl} is rejected outright (prevents the
 *       value from being interpreted as a `git clone` option), and a {@code --} argument
 *       separator is placed before the URL in the command line as defense in depth;</li>
 *   <li>the clone process is bounded by {@link #DEFAULT_CLONE_TIMEOUT} so a stalled
 *       network clone (or a credential prompt, see below) cannot hang the pipeline
 *       indefinitely;</li>
 *   <li>{@code GIT_TERMINAL_PROMPT=0} is set so a private/nonexistent repo that would
 *       otherwise make git wait on an interactive credential prompt fails fast instead.</li>
 * </ul>
 * Scheme allowlisting (e.g. rejecting {@code file://} for externally-supplied URLs) is
 * deliberately <b>not</b> done here — per design §0.5 it lives at the REST controller's
 * input validation point instead ({@code web.RequestValidation}), specifically so that
 * this class's own hermetic tests (and {@code IndexingServiceTest}'s git-integration
 * tests), which construct {@code GitCloneSource} directly against a local {@code file://}
 * origin, keep working unchanged — they bypass the controller validation layer entirely.
 */
public final class GitCloneSource implements RepositorySource {

    /**
     * Default upper bound on how long a single `git clone` invocation may run before it
     * is killed and treated as a failure (design §0.5). Not exposed as a Spring config
     * property: this class is a plain POJO instantiated directly (by tests, by the REST
     * controller), not a bean, so there is no natural injection point for it without
     * adding a factory seam that nothing else needs yet (over-engineering for a single
     * constant). Overridable via the package-private constructor below, used only by
     * {@code GitCloneSourceTest} to exercise the timeout path itself without a real
     * 60-second wait.
     */
    static final Duration DEFAULT_CLONE_TIMEOUT = Duration.ofSeconds(60);

    private final String repositoryUrl;
    private final Duration cloneTimeout;
    private Path clonedDirectory;

    public GitCloneSource(String repositoryUrl) {
        this(repositoryUrl, DEFAULT_CLONE_TIMEOUT);
    }

    GitCloneSource(String repositoryUrl, Duration cloneTimeout) {
        Objects.requireNonNull(repositoryUrl, "repositoryUrl");
        if (repositoryUrl.startsWith("-")) {
            throw new IllegalArgumentException(
                    "repositoryUrl must not start with '-' (rejected to prevent it being interpreted as a git option)");
        }
        this.repositoryUrl = repositoryUrl;
        this.cloneTimeout = Objects.requireNonNull(cloneTimeout, "cloneTimeout");
    }

    @Override
    public Path resolveLocalDirectory() throws IOException {
        Path tempDir = Files.createTempDirectory("codelearn-clone-");
        ProcessBuilder processBuilder = new ProcessBuilder(
                // "--" stops git from interpreting anything after it as an option, even if
                // a future caller's validation gap let a "-"-prefixed value slip through.
                "git", "clone", "--depth", "1", "--", repositoryUrl, tempDir.toString());
        // Prevents git from blocking forever on an interactive username/password prompt
        // for a private or nonexistent remote — such a hang would otherwise be immune to
        // CLONE_TIMEOUT below only until the timeout fires, but failing fast is strictly
        // better than waiting out the full timeout for something git can detect instantly.
        processBuilder.environment().put("GIT_TERMINAL_PROMPT", "0");
        processBuilder.redirectErrorStream(true);
        Process process;
        try {
            process = processBuilder.start();
        } catch (IOException e) {
            deleteRecursively(tempDir);
            throw e;
        }

        // The output stream is drained on a separate thread, concurrently with waitFor(),
        // rather than read-then-wait: reading only after waitFor() returns would deadlock
        // on a real (non-trivial-output) clone once git's stdout/stderr fills the OS pipe
        // buffer while nothing is consuming it (a classic ProcessBuilder pitfall) — the
        // separate thread means the process is never blocked waiting for us to read.
        StringBuilder outputBuilder = new StringBuilder();
        Thread outputReader = new Thread(() -> {
            try (var in = process.getInputStream()) {
                outputBuilder.append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // Best-effort: a failed read here does not change the timeout/exit-code
                // outcome below, only the diagnostic message's completeness.
            }
        }, "git-clone-output-reader");
        outputReader.setDaemon(true);
        outputReader.start();

        try {
            boolean finished = process.waitFor(cloneTimeout.toSeconds(), TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                deleteRecursively(tempDir);
                throw new IOException("git clone timed out after " + cloneTimeout.toSeconds()
                        + "s for " + repositoryUrl);
            }
            outputReader.join(Duration.ofSeconds(5).toMillis());
            int exitCode = process.exitValue();
            if (exitCode != 0) {
                deleteRecursively(tempDir);
                throw new IOException("git clone failed (exit " + exitCode + ") for " + repositoryUrl
                        + ": " + outputBuilder.toString().strip());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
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
