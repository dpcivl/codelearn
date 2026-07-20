package com.codelearn.llm;

/**
 * Abstraction over "generate a learning material from this prompt". The only
 * implementation is {@link SonnetGenerationClient} (a real network call to the Claude
 * API, Sonnet model); tests inject a fake/mock so {@code service.GenerationService} can
 * be exercised with zero tokens spent and zero network access — same discipline as
 * {@link SummarizationClient}/{@link HierarchicalSummaryClient}/{@link VoyageEmbeddingClient}.
 *
 * <p>The user content is split into two parameters, not one, specifically so
 * {@link SonnetGenerationClient} can mark {@code cacheableContext} with Anthropic prompt
 * caching's {@code cache_control: {type: ephemeral}} (design doc
 * week4-generation-async.md §2.e, Week 4c) while leaving {@code userMessage} uncached.
 * {@code cacheableContext} must therefore be the stable prefix — content that repeats
 * unchanged across multiple generation requests for the same repository (in practice:
 * only the repo-level summary, per design). Everything that varies per request (section,
 * material type, module summaries, retrieved chunks) belongs in {@code userMessage}
 * instead, where caching it would never pay off.
 */
public interface GenerationClient {

    /**
     * @param systemPrompt     the fixed instruction ("write a learning material from this
     *                         context") — identical across all requests, but not marked
     *                         cacheable (design §2.e: only the repo-summary block is,
     *                         intentionally a single cache breakpoint)
     * @param cacheableContext the one block of the prompt that is stable across multiple
     *                         generation requests for the same repository (the repo-level
     *                         summary) — never the whole repository (CLAUDE.md §4)
     * @param userMessage      the rest of the assembled RAG context (relevant module
     *                         summaries + retrieved chunk contents) plus the requested
     *                         section/materialType — varies per request, so caching it
     *                         would not pay off (design §2.e)
     */
    GenerationResult generate(String systemPrompt, String cacheableContext, String userMessage);
}
