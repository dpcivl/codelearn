package com.codelearn.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.ModuleSummary;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * {@link ModuleSummaryRepository#findByRepositoryId} backs {@code GenerationService
 * .relevantModuleSummaries} (Week 3) and, since design doc week6-feature-sections.md,
 * {@code RepoFeatureService}'s feature-extraction input (module summaries fed to Haiku
 * alongside the repo summary) -- {@code GET /repositories/{id}/sections} itself no longer
 * queries this repository directly (it reads {@code repo_feature} via
 * {@code RepoFeatureRepository} instead; see week6-feature-sections.md §②F, which superseded
 * the earlier week6-generation-ux.md draft where the controller used this repository and
 * returned raw module paths as section candidates). This test only pins the existing query
 * method's contract (repo isolation, empty state, and that a "" root pseudo-module round-trips
 * unfiltered -- no filtering happens at this layer).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class ModuleSummaryRepositoryTest {

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private ModuleSummaryRepository moduleSummaryRepository;

    @Test
    void findByRepositoryIdReturnsOnlyThatRepositorysModules() {
        Repository repositoryA = newRepository("isolation-a");
        Repository repositoryB = newRepository("isolation-b");
        moduleSummaryRepository.save(new ModuleSummary(repositoryA, "src/main/java/com/codelearn/web",
                "web layer summary", 10, "haiku"));
        moduleSummaryRepository.save(new ModuleSummary(repositoryA, "src/main/java/com/codelearn/service",
                "service layer summary", 12, "haiku"));
        moduleSummaryRepository.save(new ModuleSummary(repositoryB, "src/main/java/other/module",
                "other repo's module", 8, "haiku"));

        var results = moduleSummaryRepository.findByRepositoryId(repositoryA.getId());

        assertThat(results).extracting(ModuleSummary::getModulePath)
                .containsExactlyInAnyOrder(
                        "src/main/java/com/codelearn/web", "src/main/java/com/codelearn/service");
    }

    @Test
    void findByRepositoryIdReturnsEmptyListWhenNoModulesExistYet() {
        Repository repository = newRepository("no-modules-yet");

        var results = moduleSummaryRepository.findByRepositoryId(repository.getId());

        assertThat(results).isEmpty();
    }

    @Test
    void findByRepositoryIdIncludesTheRootPseudoModuleUnfiltered() {
        // "" is the pseudo-module for files directly at the repository root (ModuleSummary
        // Javadoc). The repository layer must hand it back as-is -- filtering it out of
        // section candidates is the GET /sections controller's responsibility, not this
        // repository method's (design §②A).
        Repository repository = newRepository("root-module");
        moduleSummaryRepository.save(new ModuleSummary(repository, "", "root files summary", 5, "haiku"));

        var results = moduleSummaryRepository.findByRepositoryId(repository.getId());

        assertThat(results).extracting(ModuleSummary::getModulePath).containsExactly("");
    }

    private Repository newRepository(String identifierSuffix) {
        return repositoryRepository.save(
                new Repository("local:module-summary-repo-test-" + identifierSuffix + "-" + System.nanoTime(),
                        RepositoryStatus.READY));
    }
}
