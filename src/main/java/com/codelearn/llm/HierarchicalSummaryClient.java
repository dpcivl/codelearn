package com.codelearn.llm;

import java.util.List;

/**
 * Abstraction over "summarize this module/repository from its children's summaries".
 * Sibling to {@link SummarizationClient}, not a reuse of it — that interface's contract is
 * "summarize this file's raw content", which does not fit here: per the
 * architecture invariant (CLAUDE.md §4, design §2.e), the input to both methods below is
 * ALWAYS already-generated child summaries, never raw source. The only implementation is
 * {@link HaikuHierarchicalSummaryClient}; tests inject a fake/mock (same discipline as
 * {@link SummarizationClient}/{@link VoyageEmbeddingClient}).
 */
public interface HierarchicalSummaryClient {

    /**
     * @param modulePath      repository-relative module (directory) path; "" for files at
     *                        the repository root (design §2.e)
     * @param childSummaries  the {@code file_summary} texts of every file in this module
     */
    SummaryResult summarizeModule(String modulePath, List<String> childSummaries);

    /**
     * @param repositoryIdentifier the repository's identifier (context for the prompt)
     * @param moduleSummaries      every {@code module_summary} text in this repository
     */
    SummaryResult summarizeRepository(String repositoryIdentifier, List<String> moduleSummaries);
}
