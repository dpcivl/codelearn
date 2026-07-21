package com.codelearn.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.RepoFeature;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Transactional;

/**
 * Real-Postgres round-trip for the V5 migration + {@link RepoFeature} entity (design doc
 * week6-feature-sections.md §⑥.2) — no dedicated migration-only test exists elsewhere in this
 * project (same convention {@code ModuleSummaryRepositoryTest} follows for V4), so this test
 * doubles as the schema check: if V5 were wrong, every test below would fail at Flyway/Hibernate
 * validation time, not just these assertions.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class RepoFeatureRepositoryTest {

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private RepoFeatureRepository repoFeatureRepository;

    @Test
    void findByRepositoryIdOrderByDisplayOrderReturnsOnlyThatRepositorysFeaturesInOrder() {
        Repository repositoryA = newRepository("isolation-a");
        Repository repositoryB = newRepository("isolation-b");
        repoFeatureRepository.save(new RepoFeature(repositoryA, "Second", "second desc", 1));
        repoFeatureRepository.save(new RepoFeature(repositoryA, "First", "first desc", 0));
        repoFeatureRepository.save(new RepoFeature(repositoryB, "Other repo's feature", null, 0));

        var results = repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repositoryA.getId());

        assertThat(results).extracting(RepoFeature::getLabel).containsExactly("First", "Second");
        assertThat(results).extracting(RepoFeature::getDisplayOrder).containsExactly(0, 1);
    }

    @Test
    void findByRepositoryIdOrderByDisplayOrderReturnsEmptyListWhenNoFeaturesExistYet() {
        Repository repository = newRepository("no-features-yet");

        var results = repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId());

        assertThat(results).isEmpty();
    }

    @Test
    void nullDescriptionRoundTripsAsNull() {
        Repository repository = newRepository("null-description");
        repoFeatureRepository.save(new RepoFeature(repository, "No description feature", null, 0));

        var results = repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId());

        assertThat(results).hasSize(1);
        assertThat(results.get(0).getDescription()).isNull();
    }

    @Test
    @Transactional // Spring Data derived "deleteBy" query methods require an active
    // transaction at the call site (production callers get this for free via
    // HierarchicalSummaryIndexWriter's own @Transactional methods; this direct
    // repository-level test needs it explicitly).
    void deleteByRepositoryIdRemovesOnlyThatRepositorysFeatures() {
        Repository repositoryA = newRepository("delete-a");
        Repository repositoryB = newRepository("delete-b");
        repoFeatureRepository.save(new RepoFeature(repositoryA, "A feature", "desc", 0));
        repoFeatureRepository.save(new RepoFeature(repositoryB, "B feature", "desc", 0));

        repoFeatureRepository.deleteByRepositoryId(repositoryA.getId());

        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repositoryA.getId())).isEmpty();
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repositoryB.getId())).hasSize(1);
    }

    private Repository newRepository(String identifierSuffix) {
        return repositoryRepository.save(
                new Repository("local:repo-feature-test-" + identifierSuffix + "-" + System.nanoTime(),
                        RepositoryStatus.READY));
    }
}
