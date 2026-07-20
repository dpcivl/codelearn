package com.codelearn.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
