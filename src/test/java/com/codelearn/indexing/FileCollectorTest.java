package com.codelearn.indexing;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileCollectorTest {

    private final FileCollector fileCollector = new FileCollector();

    @Test
    void collectsEligibleTextFilesAndExcludesVendoredDirectories(@TempDir Path root) throws IOException {
        writeText(root.resolve("Main.java"), "class Main {}");
        writeText(root.resolve("src/Helper.java"), "class Helper {}");
        writeText(root.resolve("node_modules/pkg/index.js"), "module.exports = {};");
        writeText(root.resolve(".git/HEAD"), "ref: refs/heads/main");
        writeText(root.resolve("build/output.class"), "compiled");

        List<Path> collected = fileCollector.collect(root);

        assertThat(collected)
                .containsExactlyInAnyOrder(Path.of("Main.java"), Path.of("src/Helper.java"));
    }

    @Test
    void excludesBinaryFiles(@TempDir Path root) throws IOException {
        writeText(root.resolve("readable.txt"), "plain text");
        Path binary = root.resolve("image.bin");
        Files.write(binary, new byte[] {0x00, 0x01, 0x02, 0x03});

        List<Path> collected = fileCollector.collect(root);

        assertThat(collected).containsExactly(Path.of("readable.txt"));
    }

    @Test
    void excludesFilesLargerThanOneMegabyte(@TempDir Path root) throws IOException {
        writeText(root.resolve("small.txt"), "small");
        Path large = root.resolve("large.txt");
        Files.write(large, new byte[(int) FileCollector.MAX_FILE_SIZE_BYTES + 1]);

        List<Path> collected = fileCollector.collect(root);

        assertThat(collected).containsExactly(Path.of("small.txt"));
    }

    @Test
    void collectsFilesWithUnrecognizedExtensionsToo(@TempDir Path root) throws IOException {
        writeText(root.resolve("config.txt"), "key=value");

        List<Path> collected = fileCollector.collect(root);

        assertThat(collected).containsExactly(Path.of("config.txt"));
    }

    @Test
    void fileExactlyAtTheOneMegabyteCapIsIncluded(@TempDir Path root) throws IOException {
        // Boundary case: the design says "> 1MB is excluded", so a file of exactly
        // MAX_FILE_SIZE_BYTES must still be collected (isWithinSizeLimit uses <=).
        Path atCap = root.resolve("atcap.bin");
        byte[] content = new byte[(int) FileCollector.MAX_FILE_SIZE_BYTES];
        java.util.Arrays.fill(content, (byte) 'a'); // non-NUL, valid ASCII so it isn't sniffed as binary
        Files.write(atCap, content);

        List<Path> collected = fileCollector.collect(root);

        assertThat(collected).containsExactly(Path.of("atcap.bin"));
    }

    @Test
    void excludesFilesWithInvalidUtf8ButNoNulByte(@TempDir Path root) throws IOException {
        // No NUL byte present, but 0xFF/0xFE are not valid standalone UTF-8 lead bytes —
        // exercises the UTF-8 decode-failure branch of isLikelyTextFile independently
        // from the NUL-byte branch (the only binary case the existing test covered).
        Files.write(root.resolve("malformed.dat"), new byte[] {(byte) 0xFF, (byte) 0xFE, 0x41, 0x42});
        writeText(root.resolve("valid.txt"), "hello");

        List<Path> collected = fileCollector.collect(root);

        assertThat(collected).containsExactly(Path.of("valid.txt"));
    }

    @Test
    void excludesVendoredDirectoriesRegardlessOfNestingDepth(@TempDir Path root) throws IOException {
        writeText(root.resolve("a/b/node_modules/c/d/deep.js"), "ignored");
        writeText(root.resolve("a/b/keep.js"), "class Keep {}");

        List<Path> collected = fileCollector.collect(root);

        assertThat(collected).containsExactly(Path.of("a/b/keep.js"));
    }

    @Test
    void excludesEachKnownVendoredDirectoryName(@TempDir Path root) throws IOException {
        writeText(root.resolve("target/Foo.class"), "x");
        writeText(root.resolve("dist/bundle.js"), "x");
        writeText(root.resolve("vendor/lib.rb"), "x");
        writeText(root.resolve("__pycache__/mod.pyc"), "x");
        writeText(root.resolve(".venv/site.py"), "x");
        writeText(root.resolve("keep/Main.java"), "class Main {}");

        List<Path> collected = fileCollector.collect(root);

        assertThat(collected).containsExactly(Path.of("keep/Main.java"));
    }

    @Test
    void excludesSymlinksThatEscapeTheRootDirectory(@TempDir Path root, @TempDir Path outside) throws IOException {
        // Regression test for the critical finding in docs/reviews/week2-indexing.md:
        // Files.isRegularFile() follows symlinks, so without an explicit symlink filter a
        // link inside the walked root pointing outside it (e.g. to a secret file elsewhere
        // on disk) would have its target content collected, hashed, summarized by Haiku,
        // and persisted as if it were repo content.
        writeText(root.resolve("Main.java"), "class Main {}");
        Path secretOutsideRoot = outside.resolve("secret.txt");
        writeText(secretOutsideRoot, "super secret content that must never leave this machine");
        Path linkInsideRoot = root.resolve("link-to-secret.txt");
        try {
            Files.createSymbolicLink(linkInsideRoot, secretOutsideRoot);
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("Symbolic links are not supported on this OS/filesystem: " + e);
            return;
        }

        List<Path> collected = fileCollector.collect(root);

        assertThat(collected).containsExactly(Path.of("Main.java"));
    }

    @Test
    void excludesSymlinksThatPointWithinTheRootTooToAvoidDoubleCollectionViaTheirTarget(@TempDir Path root)
            throws IOException {
        // A symlink whose target is inside rootDir must not cause the same content to be
        // collected twice (once via the real file, once via the link) — the fix excludes
        // ALL symlinks unconditionally, not just ones that resolve outside the root.
        writeText(root.resolve("Real.java"), "class Real {}");
        Path linkToRealFile = root.resolve("Alias.java");
        try {
            Files.createSymbolicLink(linkToRealFile, root.resolve("Real.java"));
        } catch (UnsupportedOperationException | IOException e) {
            Assumptions.abort("Symbolic links are not supported on this OS/filesystem: " + e);
            return;
        }

        List<Path> collected = fileCollector.collect(root);

        assertThat(collected).containsExactly(Path.of("Real.java"));
    }

    private static void writeText(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }
}
