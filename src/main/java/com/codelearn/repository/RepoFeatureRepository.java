package com.codelearn.repository;

import com.codelearn.domain.RepoFeature;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RepoFeatureRepository extends JpaRepository<RepoFeature, Long> {

    /** Ordered for stable chip rendering — LLM-returned order is preserved (design §②D). */
    List<RepoFeature> findByRepositoryIdOrderByDisplayOrder(Long repositoryId);

    /** Used by the delete-all + insert-all replace strategy on regeneration (design §③ 5). */
    void deleteByRepositoryId(Long repositoryId);
}
