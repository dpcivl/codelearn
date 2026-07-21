package com.codelearn.llm;

import java.util.List;

/**
 * Abstraction over "extract a list of learnable features/topics from this repository's
 * already-generated repo + module summaries" (design doc week6-feature-sections.md §②A).
 * Input is always already-generated summaries, never raw source (CLAUDE.md §4). The only
 * implementation is {@link HaikuFeatureExtractionClient}; tests inject a fake/mock (same
 * discipline as {@link HierarchicalSummaryClient}/{@link SummarizationClient}).
 */
public interface FeatureExtractionClient {

    /**
     * @param repositoryIdentifier the repository's identifier (context for the prompt)
     * @param repoSummaryText      the repository's {@code repo_summary_text} (never null —
     *                              callers only invoke this once a repository summary exists)
     * @param moduleSummaryTexts   every {@code module_summary} text in this repository
     */
    FeatureExtractionResult extractFeatures(String repositoryIdentifier, String repoSummaryText,
                                             List<String> moduleSummaryTexts);
}
