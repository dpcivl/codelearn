package com.codelearn.web.dto;

import java.time.OffsetDateTime;

/**
 * {@code POST /repositories/{id}/materials} and
 * {@code GET /repositories/{id}/materials/{materialId}} response body (design §2.d) — a
 * narrow projection of {@code domain.LearningMaterial}: no internal FK object graph
 * (e.g. the owning {@code Repository} entity) is ever serialized here, and
 * {@code sourceChunkIds} (provenance metadata, not user-facing) is deliberately not
 * exposed either, matching the exact response shape design §2.d's REST table specifies.
 */
public record MaterialResponse(Long id, String section, String materialType, String content,
                                String model, OffsetDateTime createdAt) {
}
