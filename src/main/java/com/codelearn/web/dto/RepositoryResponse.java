package com.codelearn.web.dto;

import java.time.OffsetDateTime;

/**
 * {@code POST /repositories} and {@code GET /repositories/{id}} response body (design
 * §2.d) — a deliberately narrow projection of {@code domain.Repository}: no internal FK
 * object graph (e.g. no source files/summaries) is ever serialized here.
 *
 * <p>{@code errorMessage} (Week 6, design doc week6-indexing-status.md §②A) is a fixed,
 * pre-sanitized Korean sentence (see {@code service.IndexingFailureMessages}), never the
 * raw exception text — and is non-null only while {@code status == FAILED} (write-time
 * invariant enforced in {@code IndexingService}/{@code IndexingReservationWriter}, not
 * re-checked here).
 */
public record RepositoryResponse(
        Long id, String identifier, String status, OffsetDateTime lastIndexedAt, String errorMessage) {
}
