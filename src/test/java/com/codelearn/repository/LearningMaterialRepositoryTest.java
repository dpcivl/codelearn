package com.codelearn.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.LearningMaterial;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Closes the W1 backlog item "[W4 첫 쓰기 전] learning_material.source_chunk_ids
 * (bigint[]) 왕복 스모크 테스트" (docs/backlog.md) — Week 4b is the first slice to actually
 * write {@code learning_material} rows (schema existed since Week 1, unused until now).
 * Proves {@code long[] sourceChunkIds}, mapped via {@code @JdbcTypeCode(SqlTypes.ARRAY)}
 * to the {@code bigint[]} column, round-trips through real Postgres — each repository
 * call here runs in its own transaction (no test-level @Transactional, same pattern
 * CodeChunkRepositoryTest already uses to prove its own vector(1024) round-trip), so the
 * post-save {@code findById} genuinely re-reads from the database rather than returning
 * a cached persistence-context instance.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LearningMaterialRepositoryTest {

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private LearningMaterialRepository learningMaterialRepository;

    @Test
    void sourceChunkIdsRoundTripsThroughTheBigintArrayColumn() {
        Repository repository = newRepository("roundtrip");
        long[] sourceChunkIds = {10L, 20L, 30L};

        LearningMaterial saved = learningMaterialRepository.save(new LearningMaterial(
                repository, "How does authentication work?", "explainer",
                "Generated learning material content.", sourceChunkIds, "claude-sonnet-5-test"));

        LearningMaterial reloaded = learningMaterialRepository.findById(saved.getId()).orElseThrow();

        assertThat(reloaded.getSourceChunkIds()).containsExactly(10L, 20L, 30L);
        assertThat(reloaded.getSection()).isEqualTo("How does authentication work?");
        assertThat(reloaded.getMaterialType()).isEqualTo("explainer");
        assertThat(reloaded.getContent()).isEqualTo("Generated learning material content.");
        assertThat(reloaded.getModel()).isEqualTo("claude-sonnet-5-test");
        assertThat(reloaded.getCreatedAt()).isNotNull();
    }

    @Test
    void emptySourceChunkIdsRoundTripsAsAnEmptyArrayNotNull() {
        Repository repository = newRepository("roundtrip-empty");

        LearningMaterial saved = learningMaterialRepository.save(new LearningMaterial(
                repository, "section", null, "content", new long[0], "model"));

        LearningMaterial reloaded = learningMaterialRepository.findById(saved.getId()).orElseThrow();

        assertThat(reloaded.getSourceChunkIds()).isEmpty();
    }

    @Test
    void findByIdAndRepositoryIdReturnsEmptyWhenTheMaterialBelongsToADifferentRepository() {
        Repository repositoryA = newRepository("owner-a");
        Repository repositoryB = newRepository("owner-b");
        LearningMaterial material = learningMaterialRepository.save(new LearningMaterial(
                repositoryA, "section", "type", "content", new long[] {1L}, "model"));

        assertThat(learningMaterialRepository.findByIdAndRepositoryId(material.getId(), repositoryB.getId()))
                .isEmpty();
        assertThat(learningMaterialRepository.findByIdAndRepositoryId(material.getId(), repositoryA.getId()))
                .isPresent();
    }

    @Test
    void findByRepositoryIdOrderByCreatedAtDescReturnsOnlyThatRepositorysMaterials() {
        Repository repositoryA = newRepository("list-a");
        Repository repositoryB = newRepository("list-b");
        learningMaterialRepository.save(new LearningMaterial(
                repositoryA, "section-1", "type", "content-1", new long[] {1L}, "model"));
        learningMaterialRepository.save(new LearningMaterial(
                repositoryA, "section-2", "type", "content-2", new long[] {2L}, "model"));
        learningMaterialRepository.save(new LearningMaterial(
                repositoryB, "other-repo-section", "type", "content-3", new long[] {3L}, "model"));

        var results = learningMaterialRepository.findByRepositoryIdOrderByCreatedAtDesc(repositoryA.getId());

        assertThat(results).hasSize(2)
                .extracting(LearningMaterial::getSection)
                .containsExactlyInAnyOrder("section-1", "section-2");
    }

    private Repository newRepository(String identifierSuffix) {
        return repositoryRepository.save(
                new Repository("local:material-repo-test-" + identifierSuffix + "-" + System.nanoTime(),
                        RepositoryStatus.READY));
    }
}
