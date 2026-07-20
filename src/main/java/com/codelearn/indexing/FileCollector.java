package com.codelearn.indexing;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Walks a local directory and returns candidate file paths (relative to the root) that
 * survive the collection-stage filters: excluded vendored/build directories, binary
 * files, and an oversized-file cap. Language detection and per-file processing happen
 * later in the pipeline — this stage only decides "is this file even a candidate".
 */
public class FileCollector {

    static final long MAX_FILE_SIZE_BYTES = 1_000_000; // 1MB
    private static final int BINARY_SNIFF_BYTES = 8000;

    private static final Set<String> EXCLUDED_DIR_NAMES = Set.of(
            ".git", "node_modules", "target", "build", "dist",
            ".gradle", ".idea", "vendor", "__pycache__", "venv", ".venv", ".next");

    public List<Path> collect(Path rootDir) throws IOException {
        try (Stream<Path> walk = Files.walk(rootDir)) {
            return walk
                    // Symlinks are excluded outright (not just ones that escape rootDir):
                    // Files.isRegularFile() below follows links by default, so without this
                    // filter a symlink pointing anywhere outside the walked root (e.g. to
                    // application-local.yml, an SSH key) would be read, hashed, chunked, sent
                    // to Haiku, and persisted as if it were repo content. A symlink pointing
                    // *inside* the root is also excluded here, so its target is only ever
                    // collected once, via its own real directory entry, not via the link too.
                    .filter(p -> !Files.isSymbolicLink(p))
                    .filter(Files::isRegularFile)
                    .filter(p -> !isInExcludedDir(rootDir, p))
                    .filter(this::isWithinSizeLimit)
                    .filter(this::isLikelyTextFile)
                    .map(p -> rootDir.relativize(p))
                    .sorted()
                    .toList();
        }
    }

    private boolean isInExcludedDir(Path rootDir, Path file) {
        Path relative = rootDir.relativize(file);
        for (int i = 0; i < relative.getNameCount() - 1; i++) {
            if (EXCLUDED_DIR_NAMES.contains(relative.getName(i).toString())) {
                return true;
            }
        }
        return false;
    }

    private boolean isWithinSizeLimit(Path file) {
        try {
            return Files.size(file) <= MAX_FILE_SIZE_BYTES;
        } catch (IOException e) {
            return false;
        }
    }

    /** Binary heuristic: a NUL byte in the first bytes, or invalid UTF-8, means "skip". */
    private boolean isLikelyTextFile(Path file) {
        byte[] prefix;
        try (InputStream in = Files.newInputStream(file)) {
            prefix = in.readNBytes(BINARY_SNIFF_BYTES);
        } catch (IOException e) {
            return false;
        }
        for (byte b : prefix) {
            if (b == 0) {
                return false;
            }
        }
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(prefix));
        } catch (CharacterCodingException e) {
            return false;
        }
        return true;
    }
}
