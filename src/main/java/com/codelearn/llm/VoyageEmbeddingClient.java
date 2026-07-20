package com.codelearn.llm;

import java.util.List;

/**
 * Abstraction over "embed these texts". The only implementation is
 * {@link VoyageEmbeddingRestClient} (a real network call to the Voyage API); tests inject
 * a fake/mock so the pipeline logic can be exercised with zero tokens spent and zero
 * network access — same discipline as {@link SummarizationClient}.
 */
public interface VoyageEmbeddingClient {

    /**
     * @param texts the chunk texts to embed, one call per source file (design §2.d) —
     *              the caller is responsible for keeping batches within Voyage's limits
     */
    EmbeddingBatchResult embed(List<String> texts);
}
