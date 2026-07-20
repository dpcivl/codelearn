package com.codelearn.llm;

/**
 * Result of embedding a single generation-request query string (design doc
 * week4-generation-async.md §2.b-1) — distinct from {@link EmbeddingBatchResult}, which
 * holds a batch of chunk-indexing embeddings (Voyage {@code input_type=document}). Kept
 * as its own type rather than reusing {@code EmbeddingBatchResult} with a
 * single-element list, so callers cannot accidentally mix up a query embedding with a
 * document-embedding batch at the type level.
 */
public record QueryEmbeddingResult(float[] embedding, String model, Integer inputTokens) {
}
