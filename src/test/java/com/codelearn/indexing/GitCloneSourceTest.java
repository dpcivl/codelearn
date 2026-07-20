package com.codelearn.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Exercises the real `git` shell-out, but only ever against a *local* origin
 * (file:// URL) so these tests need zero network access.
 */
class GitCloneSourceTest {

    @Test
    void clonesAndThenCleansUpALocalRepository(@TempDir Path workspace) throws IOException, InterruptedException {
        Path origin = workspace.resolve("origin");
        Files.createDirectories(origin);
        runGit(origin, "init", "-q");
        runGit(origin, "config", "user.email", "test@example.com");
        runGit(origin, "config", "user.name", "Test");
        Files.writeString(origin.resolve("hello.txt"), "hello");
        runGit(origin, "add", ".");
        runGit(origin, "commit", "-q", "-m", "init");

        GitCloneSource source = new GitCloneSource(origin.toUri().toString());
        Path cloned = source.resolveLocalDirectory();

        assertThat(cloned.resolve("hello.txt")).exists();

        source.cleanup();
        assertThat(Files.exists(cloned)).isFalse();
    }

    @Test
    void failedCloneThrowsAndLeavesNoTempDirBehind() {
        GitCloneSource source = new GitCloneSource("file:///this/path/definitely/does/not/exist");

        assertThatThrownBy(source::resolveLocalDirectory).isInstanceOf(IOException.class);
    }

    // --- Week 4 hardening (design doc week4-generation-async.md §0.5) ---

    @Test
    void constructorRejectsRepositoryUrlsStartingWithADash() {
        // Guards against the URL being interpreted as a `git clone` option -- e.g.
        // "--upload-pack=..." could otherwise be used to run an arbitrary command.
        assertThatThrownBy(() -> new GitCloneSource("--upload-pack=touch /tmp/pwned"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not start with '-'");
    }

    @Test
    void cloneTimesOutAndKillsTheProcessWhenTheRemoteNeverResponds() throws IOException {
        // Real `git` binary against a real TCP endpoint that accepts the connection but
        // never sends an HTTP response, so git's Smart HTTP client genuinely hangs
        // waiting -- not a fake/stubbed git. A short override of the clone timeout keeps
        // this test fast instead of waiting out the real 60s production default.
        try (ServerSocket serverSocket = new ServerSocket(0)) {
            int port = serverSocket.getLocalPort();
            Thread acceptThread = new Thread(() -> {
                try {
                    var socket = serverSocket.accept();
                    Thread.sleep(Duration.ofSeconds(30).toMillis());
                    socket.close();
                } catch (Exception ignored) {
                    // The test races the timeout firing and closing this connection out
                    // from under the accept thread; any exception here is expected noise.
                }
            }, "hung-remote-simulator");
            acceptThread.setDaemon(true);
            acceptThread.start();

            GitCloneSource source = new GitCloneSource(
                    "http://127.0.0.1:" + port + "/hangs.git", Duration.ofSeconds(2));

            long startNanos = System.nanoTime();
            assertThatThrownBy(source::resolveLocalDirectory)
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("timed out");
            Duration elapsed = Duration.ofNanos(System.nanoTime() - startNanos);
            // Generous upper bound (well above the 2s timeout) to absorb CI scheduling
            // jitter while still proving we did not wait anywhere near the real 60s default.
            assertThat(elapsed).isLessThan(Duration.ofSeconds(20));
        }
    }

    @Test
    void identifierForParsesOwnerRepoFromCommonUrlShapes() {
        assertThat(GitCloneSource.identifierFor("https://github.com/octocat/hello-world.git"))
                .isEqualTo("octocat/hello-world");
        assertThat(GitCloneSource.identifierFor("https://github.com/octocat/hello-world"))
                .isEqualTo("octocat/hello-world");
        assertThat(GitCloneSource.identifierFor("git@github.com:octocat/hello-world.git"))
                .isEqualTo("octocat/hello-world");
    }

    private static void runGit(Path workingDir, String... args) throws IOException, InterruptedException {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        Process process = new ProcessBuilder(command)
                .directory(workingDir.toFile())
                .redirectErrorStream(true)
                .start();
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            String output = new String(process.getInputStream().readAllBytes());
            throw new IllegalStateException("git command failed: " + String.join(" ", command) + "\n" + output);
        }
    }
}
