package com.codelearn.llm;

/**
 * Abstraction over "summarize this file's content". The only implementation in Week 2
 * is {@link HaikuSummaryClient} (a real network call to the Claude API); tests inject a
 * fake/mock so the pipeline logic can be exercised with zero tokens spent and zero
 * network access.
 */
public interface SummarizationClient {

    /**
     * @param path              repository-relative file path (context for the prompt)
     * @param language          detected language, or null if unknown
     * @param truncatedContent  file content already truncated to the input char cap
     */
    SummaryResult summarizeFile(String path, String language, String truncatedContent);
}
