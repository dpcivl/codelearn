package com.codelearn.llm;

/**
 * One extracted "feature/topic" candidate — a short label plus a one-sentence description
 * (design doc week6-feature-sections.md §②B). {@code description} may be {@code null} if the
 * model omitted it for an entry; {@code label} is never blank (blank-labeled entries are
 * dropped during parsing, see {@link HaikuFeatureExtractionClient}).
 */
public record ExtractedFeature(String label, String description) {
}
