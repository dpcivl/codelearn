package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.ModuleSummary;
import com.codelearn.domain.RepoFeature;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.llm.ExtractedFeature;
import com.codelearn.llm.FeatureExtractionClient;
import com.codelearn.llm.FeatureExtractionResult;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.ModuleSummaryRepository;
import com.codelearn.repository.RepoFeatureRepository;
import com.codelearn.repository.RepositoryRepository;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;

/**
 * Real-Postgres test of {@link RepoFeatureService}'s lazy-backfill guard (design doc
 * week6-feature-sections.md, "구현 승인 addendum") -- {@link FeatureExtractionClient} is
 * mocked so zero real Haiku calls/tokens are ever spent, but the DB round-trip (existing rows
 * vs. empty, repository state, the per-repository lock) is real.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class RepoFeatureServiceTest {

    @Autowired
    private RepoFeatureService repoFeatureService;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private RepoFeatureRepository repoFeatureRepository;

    @Autowired
    private ModuleSummaryRepository moduleSummaryRepository;

    @Autowired
    private LlmCallLogRepository llmCallLogRepository;

    @MockBean
    private FeatureExtractionClient featureExtractionClient;

    @Test
    void readyRepositoryWithNoFeaturesYetTriggersOneTimeBackfillAndPersistsTheResult() {
        Repository repository = readyRepositoryWithSummary("backfill-trigger");
        moduleSummaryRepository.save(new ModuleSummary(repository, "src", "module summary", 10, "haiku"));
        when(featureExtractionClient.extractFeatures(eq(repository.getIdentifier()), anyString(), anyList()))
                .thenReturn(new FeatureExtractionResult(
                        List.of(new ExtractedFeature("User Auth", "Login flow")), "haiku-test", 50, 20));

        List<RepoFeature> result = repoFeatureService.getSections(repository.getId());

        assertThat(result).extracting(RepoFeature::getLabel).containsExactly("User Auth");
        verify(featureExtractionClient, times(1))
                .extractFeatures(eq(repository.getIdentifier()), anyString(), anyList());
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId())).hasSize(1);
        assertThat(llmCallLogRepository.findAll().stream()
                .anyMatch(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId())
                        && "FEATURE_EXTRACTION".equals(l.getPurpose())))
                .isTrue();
    }

    @Test
    void repositoryThatAlreadyHasFeaturesNeverReextracts() {
        Repository repository = readyRepositoryWithSummary("already-has-features");
        repoFeatureRepository.save(new RepoFeature(repository, "Existing", "already there", 0));

        List<RepoFeature> result = repoFeatureService.getSections(repository.getId());

        assertThat(result).extracting(RepoFeature::getLabel).containsExactly("Existing");
        verify(featureExtractionClient, never()).extractFeatures(anyString(), anyString(), anyList());
    }

    @Test
    void notReadyRepositoryReturnsEmptyWithoutCallingTheExtractionClient() {
        Repository repository = repositoryRepository.save(
                new Repository("local:not-ready-" + System.nanoTime(), RepositoryStatus.INDEXING));

        List<RepoFeature> result = repoFeatureService.getSections(repository.getId());

        assertThat(result).isEmpty();
        verify(featureExtractionClient, never()).extractFeatures(anyString(), anyString(), anyList());
    }

    @Test
    void readyRepositoryWithNoRepoSummaryYetReturnsEmptyWithoutCallingTheExtractionClient() {
        Repository repository = repositoryRepository.save(
                new Repository("local:no-summary-" + System.nanoTime(), RepositoryStatus.READY));

        List<RepoFeature> result = repoFeatureService.getSections(repository.getId());

        assertThat(result).isEmpty();
        verify(featureExtractionClient, never()).extractFeatures(anyString(), anyString(), anyList());
    }

    @Test
    void unknownRepositoryIdThrowsRepositoryNotFoundException() {
        assertThatThrownBy(() -> repoFeatureService.getSections(999_999_999L))
                .isInstanceOf(RepositoryNotFoundException.class);
    }

    @Test
    void extractionFailureIsIsolatedAndReturnsEmptyInsteadOfPropagating() {
        Repository repository = readyRepositoryWithSummary("extraction-failure");
        when(featureExtractionClient.extractFeatures(anyString(), anyString(), anyList()))
                .thenThrow(new RuntimeException("simulated Haiku failure"));

        List<RepoFeature> result = repoFeatureService.getSections(repository.getId());

        assertThat(result).isEmpty();
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId())).isEmpty();
        // Regression guard: a RuntimeException with no usage must leave zero
        // FEATURE_EXTRACTION_FAILED rows (design §③-2's "usage or nothing" rule).
        assertThat(llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "FEATURE_EXTRACTION_FAILED".equals(l.getPurpose())))
                .isEmpty();
    }

    @Test
    void extractionFailureWithUsageIsRecordedAsAFailedFeatureExtractionCallAndStillAllowsRetry() {
        // design doc indexing-failure-cost-accounting.md §②E/§⑥: the lazy backfill's own
        // catch must record the billed usage of an LlmUpstreamException the same way
        // IndexingService's does, but crucially must NOT stamp features_extracted_at (unlike
        // logFeatureExtractionCall) -- a failed attempt must still be retryable on the next
        // GET, distinct from emptyExtractionResultIsNotRetriedOnASubsequentGetSectionsCall's
        // "successful but empty" case.
        Repository repository = readyRepositoryWithSummary("extraction-failure-with-usage");
        when(featureExtractionClient.extractFeatures(anyString(), anyString(), anyList()))
                .thenThrow(new com.codelearn.llm.LlmUpstreamException(
                        "no content", "FEATURE_EXTRACTION_FAILED", "haiku-test", 25, 0));

        List<RepoFeature> result = repoFeatureService.getSections(repository.getId());

        assertThat(result).isEmpty();
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId())).isEmpty();
        assertThat(repositoryRepository.findById(repository.getId()).orElseThrow().getFeaturesExtractedAt())
                .isNull();

        List<com.codelearn.domain.LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "FEATURE_EXTRACTION_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).hasSize(1);
        assertThat(failedLogs.get(0).getInputTokens()).isEqualTo(25);
        assertThat(failedLogs.get(0).getOutputTokens()).isEqualTo(0);
    }

    @Test
    void emptyExtractionResultLogsTheCallButPersistsNoFeatures() {
        Repository repository = readyRepositoryWithSummary("empty-extraction");
        when(featureExtractionClient.extractFeatures(anyString(), anyString(), anyList()))
                .thenReturn(new FeatureExtractionResult(List.of(), "haiku-test", 30, 5));

        List<RepoFeature> result = repoFeatureService.getSections(repository.getId());

        assertThat(result).isEmpty();
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId())).isEmpty();
        assertThat(llmCallLogRepository.findAll().stream()
                .anyMatch(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId())
                        && "FEATURE_EXTRACTION".equals(l.getPurpose())))
                .isTrue();
    }

    @Test
    void emptyExtractionResultIsNotRetriedOnASubsequentGetSectionsCall() {
        // Week 6 critical-fix regression test (review week6-feature-sections.md §3, critical):
        // before the features_extracted_at marker, a second GET for the same repository would
        // see repo_feature still empty and call the (paid) extraction client again on every
        // request -- this pins that a successful-but-empty attempt is remembered instead.
        Repository repository = readyRepositoryWithSummary("empty-extraction-no-retry");
        when(featureExtractionClient.extractFeatures(anyString(), anyString(), anyList()))
                .thenReturn(new FeatureExtractionResult(List.of(), "haiku-test", 30, 5));

        List<RepoFeature> first = repoFeatureService.getSections(repository.getId());
        List<RepoFeature> second = repoFeatureService.getSections(repository.getId());

        assertThat(first).isEmpty();
        assertThat(second).isEmpty();
        verify(featureExtractionClient, times(1))
                .extractFeatures(anyString(), anyString(), anyList());
        assertThat(repositoryRepository.findById(repository.getId()).orElseThrow().getFeaturesExtractedAt())
                .isNotNull();
    }

    @Test
    void extractionFailureIsRetriedOnASubsequentGetSectionsCall() {
        // Mirror of the above for the hard-failure branch: extractFeatures() itself throwing
        // means no response was ever received, so (unlike the empty-result case) the marker
        // must NOT be set and the next request is allowed to try again -- otherwise a
        // transient Anthropic outage would permanently starve a repository of feature chips.
        Repository repository = readyRepositoryWithSummary("failure-then-retry");
        when(featureExtractionClient.extractFeatures(anyString(), anyString(), anyList()))
                .thenThrow(new RuntimeException("simulated transient failure"))
                .thenReturn(new FeatureExtractionResult(
                        List.of(new ExtractedFeature("Recovered Feature", "x")), "haiku-test", 10, 5));

        List<RepoFeature> first = repoFeatureService.getSections(repository.getId());
        assertThat(first).isEmpty();
        assertThat(repositoryRepository.findById(repository.getId()).orElseThrow().getFeaturesExtractedAt())
                .isNull();

        List<RepoFeature> second = repoFeatureService.getSections(repository.getId());

        assertThat(second).extracting(RepoFeature::getLabel).containsExactly("Recovered Feature");
        verify(featureExtractionClient, times(2))
                .extractFeatures(anyString(), anyString(), anyList());
    }

    @Test
    void differentRepositoriesAreIsolatedFromEachOther() {
        Repository repositoryA = readyRepositoryWithSummary("isolation-a");
        Repository repositoryB = readyRepositoryWithSummary("isolation-b");
        repoFeatureRepository.save(new RepoFeature(repositoryA, "A Feature", "a", 0));
        when(featureExtractionClient.extractFeatures(eq(repositoryB.getIdentifier()), anyString(), anyList()))
                .thenReturn(new FeatureExtractionResult(
                        List.of(new ExtractedFeature("B Feature", "b")), "haiku-test", 10, 5));

        List<RepoFeature> resultA = repoFeatureService.getSections(repositoryA.getId());
        List<RepoFeature> resultB = repoFeatureService.getSections(repositoryB.getId());

        assertThat(resultA).extracting(RepoFeature::getLabel).containsExactly("A Feature");
        assertThat(resultB).extracting(RepoFeature::getLabel).containsExactly("B Feature");
        verify(featureExtractionClient, never())
                .extractFeatures(eq(repositoryA.getIdentifier()), anyString(), anyList());
    }

    @Test
    void concurrentFirstRequestsForTheSameRepositoryTriggerOnlyOneExtractionCall() throws Exception {
        // Race-safety guard (RepoFeatureService Javadoc): two simultaneous "first ever"
        // requests for the same repository must not both pay for a real Haiku call.
        Repository repository = readyRepositoryWithSummary("concurrent-backfill");
        when(featureExtractionClient.extractFeatures(eq(repository.getIdentifier()), anyString(), anyList()))
                .thenReturn(new FeatureExtractionResult(
                        List.of(new ExtractedFeature("Concurrent Feature", "x")), "haiku-test", 10, 5));

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        try {
            Callable<List<RepoFeature>> race = () -> {
                barrier.await(5, TimeUnit.SECONDS);
                return repoFeatureService.getSections(repository.getId());
            };
            Future<List<RepoFeature>> first = executor.submit(race);
            Future<List<RepoFeature>> second = executor.submit(race);

            List<RepoFeature> firstResult = first.get(10, TimeUnit.SECONDS);
            List<RepoFeature> secondResult = second.get(10, TimeUnit.SECONDS);

            assertThat(firstResult).extracting(RepoFeature::getLabel).containsExactly("Concurrent Feature");
            assertThat(secondResult).extracting(RepoFeature::getLabel).containsExactly("Concurrent Feature");
            verify(featureExtractionClient, times(1))
                    .extractFeatures(eq(repository.getIdentifier()), anyString(), anyList());
        } finally {
            executor.shutdownNow();
        }
    }

    private Repository readyRepositoryWithSummary(String identifierSuffix) {
        Repository repository = new Repository(
                "local:repo-feature-service-test-" + identifierSuffix + "-" + System.nanoTime(),
                RepositoryStatus.READY);
        repository.setRepoSummaryText("a repository summary");
        repository.setRepoSummaryModel("haiku-test");
        return repositoryRepository.save(repository);
    }
}
