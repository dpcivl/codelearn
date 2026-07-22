package com.codelearn.service;

import com.codelearn.domain.RepositoryStatus;

/**
 * Deletion was requested for a repository that is still {@code PENDING} or
 * {@code INDEXING} (design doc repository-deletion.md §②B/§④R1). Deleting mid-index would
 * let the background indexing thread keep spending Haiku/embedding calls against a
 * repository row that no longer exists — inserts fail silently (caught per-file) and the
 * final {@code repository.save(READY)} becomes a silent 0-row UPDATE, so the cost is spent
 * with no observable failure anywhere. Mapped to a 409 response by
 * {@code web.ApiExceptionHandler}, same family as {@link RepositoryNotReadyException}/
 * {@link DuplicateIndexingException}. READY/FAILED repositories are never rejected here.
 *
 * <p>Message is a fixed Korean sentence plus the repository id/status only — no vendor or
 * filesystem detail — so it is safe to expose to the client as-is (same rationale as
 * {@code IndexingFailureMessages}' sanitized strings).
 */
public class RepositoryDeletionNotAllowedException extends RuntimeException {

    public RepositoryDeletionNotAllowedException(Long repositoryId, RepositoryStatus status) {
        super("레포 id " + repositoryId + "는 현재 " + status
                + " 상태입니다 — 인덱싱 중에는 삭제할 수 없습니다. 완료 후 다시 시도하세요.");
    }
}
