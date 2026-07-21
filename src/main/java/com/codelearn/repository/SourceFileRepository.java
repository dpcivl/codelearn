package com.codelearn.repository;

import com.codelearn.domain.SourceFile;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SourceFileRepository extends JpaRepository<SourceFile, Long> {
    Optional<SourceFile> findByRepositoryIdAndPath(Long repositoryId, String path);

    /** Used by the indexing pipeline to detect files that were deleted on disk since the last run. */
    List<SourceFile> findByRepositoryId(Long repositoryId);

    /**
     * Week 6 progress endpoint (design doc week6-indexing-status.md §②B) —
     * {@code filesCollected}: files written so far in this (re)index run. Covered by the
     * existing {@code idx_source_file_repository} index.
     */
    long countByRepositoryId(Long repositoryId);
}
