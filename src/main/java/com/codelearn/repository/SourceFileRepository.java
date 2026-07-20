package com.codelearn.repository;

import com.codelearn.domain.SourceFile;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SourceFileRepository extends JpaRepository<SourceFile, Long> {
    Optional<SourceFile> findByRepositoryIdAndPath(Long repositoryId, String path);

    /** Used by the indexing pipeline to detect files that were deleted on disk since the last run. */
    List<SourceFile> findByRepositoryId(Long repositoryId);
}
