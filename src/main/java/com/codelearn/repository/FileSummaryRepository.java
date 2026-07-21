package com.codelearn.repository;

import com.codelearn.domain.FileSummary;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface FileSummaryRepository extends JpaRepository<FileSummary, Long> {
    /** Removes the stale summary of a file being re-summarized (content changed since last index). */
    void deleteBySourceFileId(Long sourceFileId);

    /**
     * Bulk lookup for the hierarchical summary pass: one query for every file in a
     * repository rather than one query per file (N+1 defense, design §4 risk hunting).
     */
    List<FileSummary> findBySourceFileIdIn(List<Long> sourceFileIds);

    /**
     * Week 6 progress endpoint (design doc week6-indexing-status.md §②B) —
     * {@code filesSummarized}: joins through {@code sourceFile.repository.id} (no direct
     * {@code repository_id} column on {@code file_summary}), covered by
     * {@code idx_file_summary_source_file} + {@code idx_source_file_repository}.
     */
    @Query("SELECT COUNT(fs) FROM FileSummary fs WHERE fs.sourceFile.repository.id = :repositoryId")
    long countByRepositoryId(@Param("repositoryId") Long repositoryId);
}
