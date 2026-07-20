package com.codelearn.indexing;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Splits a file's content into chunks (design §2.b):
 * - If the language has recognized function/class boundaries in the file, cut on those
 *   boundaries, merging consecutive small ones until a target size (~150 lines or
 *   ~2000 chars) is reached, then cutting at the next boundary. No overlap, since the
 *   boundary itself is a meaningful unit.
 * - Otherwise (unrecognized language, or no boundaries found), fall back to a fixed
 *   100-line window with 10-line overlap.
 */
public class Chunker {

    static final int TARGET_LINES = 150;
    static final int TARGET_CHARS = 2000;
    static final int FALLBACK_WINDOW_LINES = 100;
    static final int FALLBACK_OVERLAP_LINES = 10;

    public List<ChunkResult> chunk(String content, String language) {
        List<String> lines = toLines(content);
        if (lines.isEmpty()) {
            return List.of();
        }
        List<BoundaryMatch> boundaries = LanguageBoundaries.findBoundaries(lines, language);
        if (boundaries.isEmpty()) {
            return fixedWindowChunks(lines);
        }
        return structuralChunks(lines, boundaries);
    }

    private List<ChunkResult> structuralChunks(List<String> lines, List<BoundaryMatch> boundaries) {
        List<ChunkResult> chunks = new ArrayList<>();
        int n = lines.size();
        int segStart = 0;
        String segSymbol = null;
        int boundaryPointer = 0;
        int accumulatedChars = 0;

        if (boundaries.get(0).lineIndex() == 0) {
            segSymbol = boundaries.get(0).symbolName();
            boundaryPointer = 1;
        }

        for (int i = 0; i < n; i++) {
            accumulatedChars += lines.get(i).length() + 1;
            int linesInChunkSoFar = i - segStart + 1;
            boolean reachedTarget = linesInChunkSoFar >= TARGET_LINES || accumulatedChars >= TARGET_CHARS;
            boolean nextLineIsBoundary = boundaryPointer < boundaries.size()
                    && boundaries.get(boundaryPointer).lineIndex() == i + 1;
            boolean isLastLine = i == n - 1;

            if (reachedTarget && nextLineIsBoundary) {
                chunks.add(buildChunk(lines, segStart, i, segSymbol));
                segStart = i + 1;
                segSymbol = boundaries.get(boundaryPointer).symbolName();
                boundaryPointer++;
                accumulatedChars = 0;
            } else if (isLastLine) {
                chunks.add(buildChunk(lines, segStart, i, segSymbol));
            } else if (nextLineIsBoundary) {
                // Target not reached yet: merge this boundary's segment into the current
                // chunk instead of cutting. If the chunk so far is unclaimed preamble
                // (e.g. package/import lines before the first class), this boundary
                // becomes the chunk's representative symbol; otherwise the earlier
                // (first) symbol in the chunk keeps representing it.
                if (segSymbol == null) {
                    segSymbol = boundaries.get(boundaryPointer).symbolName();
                }
                boundaryPointer++;
            }
        }
        return chunks;
    }

    private List<ChunkResult> fixedWindowChunks(List<String> lines) {
        List<ChunkResult> chunks = new ArrayList<>();
        int n = lines.size();
        if (n <= FALLBACK_WINDOW_LINES) {
            chunks.add(buildChunk(lines, 0, n - 1, null));
            return chunks;
        }
        int start = 0;
        while (start < n) {
            int end = Math.min(start + FALLBACK_WINDOW_LINES - 1, n - 1);
            chunks.add(buildChunk(lines, start, end, null));
            if (end == n - 1) {
                break;
            }
            start = end - FALLBACK_OVERLAP_LINES + 1;
        }
        return chunks;
    }

    private ChunkResult buildChunk(List<String> lines, int startIdx, int endIdx, String symbolName) {
        String text = String.join("\n", lines.subList(startIdx, endIdx + 1));
        return new ChunkResult(text, symbolName, startIdx + 1, endIdx + 1);
    }

    private List<String> toLines(String content) {
        if (content.isEmpty()) {
            return List.of();
        }
        // split(-1) keeps a trailing empty element when content ends with '\n'; that
        // element is not a real line (nothing follows the final newline) and is dropped.
        String[] rawLines = content.split("\n", -1);
        int lineCount = rawLines.length;
        if (lineCount > 0 && rawLines[lineCount - 1].isEmpty()) {
            lineCount--;
        }
        if (lineCount == 0) {
            return List.of();
        }
        return List.of(Arrays.copyOf(rawLines, lineCount));
    }
}
