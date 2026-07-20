package com.codelearn.repository;

import com.codelearn.domain.CodeChunk;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CodeChunkRepository extends JpaRepository<CodeChunk, Long> {
    /** Removes chunks of a file being re-chunked (content changed since last index). */
    void deleteBySourceFileId(Long sourceFileId);
}
