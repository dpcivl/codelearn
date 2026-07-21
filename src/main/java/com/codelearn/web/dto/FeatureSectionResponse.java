package com.codelearn.web.dto;

/**
 * {@code GET /repositories/{id}/sections} response item (design doc
 * week6-feature-sections.md §②F) — replaces the Week 6 UX draft's plain {@code List<String>}
 * of module paths with a feature label + one-line description, {@code display_order}
 * preserved from {@code repo_feature}.
 */
public record FeatureSectionResponse(String label, String description) {
}
