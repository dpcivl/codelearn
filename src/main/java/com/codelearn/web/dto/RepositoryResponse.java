package com.codelearn.web.dto;

import java.time.OffsetDateTime;

/**
 * {@code POST /repositories} and {@code GET /repositories/{id}} response body (design
 * §2.d) — a deliberately narrow projection of {@code domain.Repository}: no internal FK
 * object graph (e.g. no source files/summaries) is ever serialized here.
 */
public record RepositoryResponse(Long id, String identifier, String status, OffsetDateTime lastIndexedAt) {
}
