package com.codelearn.llm;

/**
 * Result of a single Sonnet learning-material generation call, including the token usage
 * reported by the API. Sibling to {@link SummaryResult} but deliberately not the same
 * type — {@code SummaryResult.summaryText()} names the field for "a short summary of
 * something", which does not fit a full learning-material body (design doc
 * week4-generation-async.md §2.a).
 */
public record GenerationResult(String content, String model, Integer inputTokens, Integer outputTokens) {
}
