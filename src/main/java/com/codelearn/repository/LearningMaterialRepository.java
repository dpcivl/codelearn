package com.codelearn.repository;

import com.codelearn.domain.LearningMaterial;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface LearningMaterialRepository extends JpaRepository<LearningMaterial, Long> {

    /** {@code GET /repositories/{id}/materials} — newest first, content excluded by the DTO projection. */
    List<LearningMaterial> findByRepositoryIdOrderByCreatedAtDesc(Long repositoryId);

    /**
     * {@code GET /repositories/{id}/materials/{materialId}} — scoped by repositoryId too
     * so a material id that exists but belongs to a different repository 404s rather
     * than leaking cross-repository data.
     */
    Optional<LearningMaterial> findByIdAndRepositoryId(Long id, Long repositoryId);

    /** Week 6 cost report (design doc week6-cost-report.md §2): denominator of
     * {@code avgGenerationCostPerMaterialUsd} when the report is scoped to one repository. */
    long countByRepositoryId(Long repositoryId);
}
