package com.codelearn.repository;

import com.codelearn.domain.FileSummary;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FileSummaryRepository extends JpaRepository<FileSummary, Long> {
    /** Removes the stale summary of a file being re-summarized (content changed since last index). */
    void deleteBySourceFileId(Long sourceFileId);
}
