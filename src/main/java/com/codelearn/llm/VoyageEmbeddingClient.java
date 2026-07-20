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
     *              Uses Voyage {@code input_type=document} (indexing-side asymmetric
     *              embedding).
     */
    EmbeddingBatchResult embed(List<String> texts);

    /**
     * Embeds a single generation-request query string (design doc
     * week4-generation-async.md §2.b-1). Uses Voyage {@code input_type=query} — distinct
     * from {@link #embed(List)}'s {@code input_type=document} — required to get correct
     * asymmetric-search relevance out of Voyage's retrieval-tuned embeddings (design R7).
     * Called once per generation request (a new, repeating cost source vs. indexing's
     * incremental/finite embed calls — see design R6).
     */
    QueryEmbeddingResult embedQuery(String text);
}
