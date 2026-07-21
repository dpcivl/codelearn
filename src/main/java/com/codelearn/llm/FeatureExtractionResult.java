package com.codelearn.llm;

import java.util.List;

/**
 * Result of a single feature-extraction LLM call (design doc week6-feature-sections.md §②E).
 * {@code features} is empty (never null) when the model returned no parseable JSON array —
 * that is a normal, non-exceptional outcome (§②B "빈/실패 시"), distinct from the HTTP call
 * itself failing (which the client throws for, same as {@link HierarchicalSummaryClient}).
 * {@code model}/{@code inputTokens}/{@code outputTokens} are always populated when the HTTP
 * call succeeded (even if {@code features} ends up empty) so the caller can still write a
 * {@code llm_call_log} row — cost narrative completeness must not depend on parse success.
 */
public record FeatureExtractionResult(List<ExtractedFeature> features, String model,
                                       Integer inputTokens, Integer outputTokens) {
}
