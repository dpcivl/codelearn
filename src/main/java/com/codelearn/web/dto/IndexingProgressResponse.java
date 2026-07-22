package com.codelearn.web.dto;

import java.time.OffsetDateTime;

/**
 * {@code GET /repositories/{id}/progress} response body (design doc
 * week6-indexing-status.md §②B). Deliberately has no denominator/percent field — see
 * {@code service.IndexingProgressService} Javadoc for why ("미확정 total" problem).
 *
 * @param phase        one of {@code COLLECTING/SUMMARIZING/EMBEDDING/FINALIZING}, or
 *                      {@code null} whenever {@code status != INDEXING} (the heuristic is
 *                      meaningless outside that state).
 * @param lastActivityAt latest {@code llm_call_log.created_at} for this repository, or
 *                        {@code null} if no LLM call has been logged yet.
 * @param indexingStartedAt when the current indexing run was reserved (design doc
 *                          indexing-ux-elapsed.md §②B), or {@code null} if the repository
 *                          has never been (re)indexed since the V8 migration -- lets the
 *                          frontend render a live elapsed-time counter without an ETA.
 */
public record IndexingProgressResponse(
        Long repositoryId,
        String status,
        String phase,
        long filesCollected,
        long filesSummarized,
        long chunksTotal,
        long chunksEmbedded,
        OffsetDateTime lastActivityAt,
        OffsetDateTime indexingStartedAt) {
}
