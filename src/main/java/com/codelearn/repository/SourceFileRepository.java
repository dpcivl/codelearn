package com.codelearn.repository;

import com.codelearn.domain.SourceFile;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SourceFileRepository extends JpaRepository<SourceFile, Long> {
    Optional<SourceFile> findByRepositoryIdAndPath(Long repositoryId, String path);
}
