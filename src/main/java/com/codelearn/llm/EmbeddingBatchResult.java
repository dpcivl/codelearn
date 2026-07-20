package com.codelearn.llm;

import java.util.List;

/**
 * Result of a single Voyage embedding call for a batch of texts. {@code embeddings} is
 * index-aligned with the {@code texts} list passed to {@link VoyageEmbeddingClient#embed}
 * (position i in the input corresponds to position i here) — the Voyage response's own
 * {@code index} field is used to restore this order before the result is built, since the
 * API does not document a strict same-order guarantee. There is no output-token concept
 * for embeddings (the response is a vector, not generated text), so only input tokens
 * are reported.
 */
public record EmbeddingBatchResult(List<float[]> embeddings, String model, Integer inputTokens) {
}
