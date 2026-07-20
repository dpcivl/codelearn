/**
 * Claude/Voyage API integration (summarization, generation, embeddings).
 * Week 2 added the project's first LLM call: Haiku-based file summarization via
 * {@link com.codelearn.llm.HaikuSummaryClient} (Spring RestClient, no SDK dependency).
 * Week 3 adds Voyage embeddings ({@link com.codelearn.llm.VoyageEmbeddingClient}) and
 * Haiku-based hierarchical (module/repo) summaries
 * ({@link com.codelearn.llm.HierarchicalSummaryClient}). Sonnet-based generation follows
 * in Week 4.
 */
package com.codelearn.llm;
