package com.codelearn.web.dto;

import java.time.OffsetDateTime;

/**
 * {@code GET /repositories/{id}/materials} list-item response body (design §2.d) —
 * deliberately excludes {@code content} to keep the list payload small (design §2.d
 * "본문 제외 — 페이로드 절약").
 */
public record MaterialSummaryResponse(Long id, String section, String materialType, OffsetDateTime createdAt) {
}
