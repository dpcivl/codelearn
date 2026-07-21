package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.RepoFeature;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.llm.ExtractedFeature;
import com.codelearn.llm.FeatureExtractionResult;
import com.codelearn.llm.LlmCostCalculator;
import com.codelearn.llm.LlmUpstreamException;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.RepoFeatureRepository;
import com.codelearn.repository.RepositoryRepository;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Real-Postgres test of {@link HierarchicalSummaryIndexWriter}'s Week 6 additions (design doc
 * week6-feature-sections.md §⑥.4) -- no test file existed for this class before this slice
 * (its Week 3 methods were only ever exercised indirectly via {@code IndexingServiceTest}); the
 * new methods are narrow enough to warrant direct coverage here rather than only-indirect.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class HierarchicalSummaryIndexWriterTest {

    @Autowired
    private HierarchicalSummaryIndexWriter writer;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private RepoFeatureRepository repoFeatureRepository;

    @Autowired
    private LlmCallLogRepository llmCallLogRepository;

    @Autowired
    private LlmCostCalculator llmCostCalculator;

    @Test
    void logFeatureExtractionCallAlwaysWritesALlmCallLogRowRegardlessOfWhetherFeaturesWereEmpty() {
        Repository repository = newRepository("log-empty");
        FeatureExtractionResult emptyResult = new FeatureExtractionResult(List.of(), "haiku-test", 100, 20);

        writer.logFeatureExtractionCall(repository, emptyResult);

        List<LlmCallLog> logs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .toList();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getPurpose()).isEqualTo("FEATURE_EXTRACTION");
        assertThat(logs.get(0).getModel()).isEqualTo("haiku-test");
        assertThat(logs.get(0).getInputTokens()).isEqualTo(100);
        assertThat(logs.get(0).getOutputTokens()).isEqualTo(20);
    }

    @Test
    void logFeatureExtractionCallStampsTheRepositorysFeaturesExtractedAtMarker() {
        // Week 6 critical-fix (review week6-feature-sections.md §3): this is the write that
        // RepoFeatureService's lazy backfill guard relies on to distinguish "attempted, don't
        // retry" from "never attempted" -- independent of whether any repo_feature rows result.
        Repository repository = newRepository("marker-set");
        assertThat(repository.getFeaturesExtractedAt()).isNull();
        FeatureExtractionResult emptyResult = new FeatureExtractionResult(List.of(), "haiku-test", 10, 2);

        writer.logFeatureExtractionCall(repository, emptyResult);

        Repository reloaded = repositoryRepository.findById(repository.getId()).orElseThrow();
        assertThat(reloaded.getFeaturesExtractedAt()).isNotNull();
    }

    @Test
    void clearRepoFeaturesAlsoResetsTheFeaturesExtractedAtMarker() {
        Repository repository = newRepository("marker-reset");
        writer.logFeatureExtractionCall(repository,
                new FeatureExtractionResult(List.of(), "haiku-test", 10, 2));
        assertThat(repositoryRepository.findById(repository.getId()).orElseThrow().getFeaturesExtractedAt())
                .isNotNull();

        writer.clearRepoFeatures(repository);

        Repository reloaded = repositoryRepository.findById(repository.getId()).orElseThrow();
        assertThat(reloaded.getFeaturesExtractedAt()).isNull();
    }

    @Test
    void logFeatureExtractionCallComputesEstimatedCostViaLlmCostCalculator() {
        Repository repository = newRepository("log-cost");
        FeatureExtractionResult result =
                new FeatureExtractionResult(List.of(), "claude-haiku-4-5-20251001", 1000, 200);

        writer.logFeatureExtractionCall(repository, result);

        LlmCallLog logEntry = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .findFirst().orElseThrow();
        assertThat(logEntry.getEstimatedCost())
                .isNotNull()
                .isEqualTo(llmCostCalculator.estimate("claude-haiku-4-5-20251001", 1000, 200));
    }

    @Test
    void writeRepoFeaturesReplacesExistingRowsWithTheNewSetInOrder() {
        Repository repository = newRepository("replace");
        writer.writeRepoFeatures(repository, List.of(
                new ExtractedFeature("Old Feature", "stale")));
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId()))
                .extracting(RepoFeature::getLabel).containsExactly("Old Feature");

        writer.writeRepoFeatures(repository, List.of(
                new ExtractedFeature("New Feature A", "a"),
                new ExtractedFeature("New Feature B", "b")));

        List<RepoFeature> features = repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId());
        assertThat(features).extracting(RepoFeature::getLabel).containsExactly("New Feature A", "New Feature B");
        assertThat(features).extracting(RepoFeature::getDisplayOrder).containsExactly(0, 1);
        assertThat(features).noneMatch(f -> f.getLabel().equals("Old Feature"));
    }

    @Test
    void clearRepoFeaturesRemovesAllRowsForThatRepositoryOnly() {
        Repository repositoryA = newRepository("clear-a");
        Repository repositoryB = newRepository("clear-b");
        writer.writeRepoFeatures(repositoryA, List.of(new ExtractedFeature("A", "a")));
        writer.writeRepoFeatures(repositoryB, List.of(new ExtractedFeature("B", "b")));

        writer.clearRepoFeatures(repositoryA);

        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repositoryA.getId())).isEmpty();
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repositoryB.getId())).hasSize(1);
    }

    // --- logFailedCall tests (design doc indexing-failure-cost-accounting.md §⑥) ---

    @Test
    void logFailedCallWritesALlmCallLogRowWithTheExceptionsModelTokensAndPurpose() {
        Repository repository = newRepository("failed-module");
        LlmUpstreamException failure = new LlmUpstreamException(
                "no content", "MODULE_SUMMARY_FAILED", "haiku-test", 20, 0);

        writer.logFailedCall(repository, failure);

        List<LlmCallLog> logs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .toList();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getPurpose()).isEqualTo("MODULE_SUMMARY_FAILED");
        assertThat(logs.get(0).getModel()).isEqualTo("haiku-test");
        assertThat(logs.get(0).getInputTokens()).isEqualTo(20);
        assertThat(logs.get(0).getOutputTokens()).isEqualTo(0);
    }

    @Test
    void logFailedCallReadsWhicheverPurposeIsOnTheException() {
        // Shared by module/repo/feature-extraction call sites (design §③-2) -- the purpose
        // string is whatever the exception carries, not hardcoded per call site.
        Repository repository = newRepository("failed-repo-purpose");
        LlmUpstreamException failure = new LlmUpstreamException(
                "no usable text content", "REPO_SUMMARY_FAILED", "haiku-test", 30, 0);

        writer.logFailedCall(repository, failure);

        LlmCallLog logEntry = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .findFirst().orElseThrow();
        assertThat(logEntry.getPurpose()).isEqualTo("REPO_SUMMARY_FAILED");
    }

    @Test
    void logFailedCallDoesNotStampTheFeaturesExtractedAtMarker() {
        // Unlike logFeatureExtractionCall, a failed attempt must remain retryable -- pins the
        // asymmetry RepoFeatureService.backfill's catch depends on (design §②E).
        Repository repository = newRepository("failed-no-marker");
        LlmUpstreamException failure = new LlmUpstreamException(
                "no content", "FEATURE_EXTRACTION_FAILED", "haiku-test", 25, 0);

        writer.logFailedCall(repository, failure);

        Repository reloaded = repositoryRepository.findById(repository.getId()).orElseThrow();
        assertThat(reloaded.getFeaturesExtractedAt()).isNull();
    }

    @Test
    void logFailedCallComputesEstimatedCostViaLlmCostCalculatorLikeTheSuccessPathDoes() {
        Repository repository = newRepository("failed-cost");
        LlmUpstreamException failure = new LlmUpstreamException(
                "no content", "MODULE_SUMMARY_FAILED", "claude-haiku-4-5-20251001", 1000, 200);

        writer.logFailedCall(repository, failure);

        LlmCallLog logEntry = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .findFirst().orElseThrow();
        assertThat(logEntry.getEstimatedCost())
                .isNotNull()
                .isEqualTo(llmCostCalculator.estimate("claude-haiku-4-5-20251001", 1000, 200));
    }

    private Repository newRepository(String identifierSuffix) {
        return repositoryRepository.save(
                new Repository("local:hsiw-test-" + identifierSuffix + "-" + System.nanoTime(),
                        RepositoryStatus.READY));
    }
}
