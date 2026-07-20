package com.codelearn.repository;

import com.codelearn.domain.ModuleSummary;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ModuleSummaryRepository extends JpaRepository<ModuleSummary, Long> {
    Optional<ModuleSummary> findByRepositoryIdAndModulePath(Long repositoryId, String modulePath);

    /** Used by the hierarchical summary pass to find existing modules and to build the repo-summary input. */
    List<ModuleSummary> findByRepositoryId(Long repositoryId);
}
