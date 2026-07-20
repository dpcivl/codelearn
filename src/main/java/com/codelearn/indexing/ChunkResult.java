package com.codelearn.indexing;

/**
 * One chunk produced by {@link Chunker}, ready to become a {@code code_chunk} row
 * (embedding stays null in Week 2; it is filled in Week 3).
 * Line numbers are 1-based, inclusive.
 */
public record ChunkResult(String content, String symbolName, int startLine, int endLine) {
}
