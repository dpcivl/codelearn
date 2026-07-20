package com.codelearn.service;

/**
 * Summary counters for one indexing run, mainly for logging/tests to show how many
 * files were reused via the incremental hash-skip vs. actually (re)processed.
 */
public record IndexingResult(int processed, int skipped, int failed, int deleted) {
}
