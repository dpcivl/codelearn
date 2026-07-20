package com.codelearn.repository;

import com.codelearn.domain.FileSummary;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FileSummaryRepository extends JpaRepository<FileSummary, Long> {
    /** Removes the stale summary of a file being re-summarized (content changed since last index). */
    void deleteBySourceFileId(Long sourceFileId);

    /**
     * Bulk lookup for the hierarchical summary pass: one query for every file in a
     * repository rather than one query per file (N+1 defense, design §4 risk hunting).
     */
    List<FileSummary> findBySourceFileIdIn(List<Long> sourceFileIds);
}
