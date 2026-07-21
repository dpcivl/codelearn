package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.codelearn.repository.LearningMaterialRepository;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.ModelCostAggregate;
import com.codelearn.repository.PurposeCostAggregate;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.web.dto.CostReportResponse;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Plain Mockito unit test (design doc week6-cost-report.md §⑥.2) — no Spring context, no
 * DB, no LLM. {@link LlmCallLogRepository}/{@link LearningMaterialRepository}/
 * {@link RepositoryRepository} are hand-mocked to return pre-built aggregate rows so only
 * {@link CostReportService}'s own classification/average/null-guard logic is exercised.
 */
class CostReportServiceTest {

    private LlmCallLogRepository llmCallLogRepository;
    private LearningMaterialRepository learningMaterialRepository;
    private RepositoryRepository repositoryRepository;
    private CostReportService costReportService;

    @BeforeEach
    void setUp() {
        llmCallLogRepository = mock(LlmCallLogRepository.class);
        learningMaterialRepository = mock(LearningMaterialRepository.class);
        repositoryRepository = mock(RepositoryRepository.class);
        costReportService = new CostReportService(llmCallLogRepository, learningMaterialRepository, repositoryRepository);
    }

    @Test
    void globalReportClassifiesTheSixKnownPurposesIntoIndexingAndGenerationBuckets() {
        when(llmCallLogRepository.aggregateByPurpose(null)).thenReturn(List.of(
                new PurposeCostAggregate("FILE_SUMMARY", 3L, 3L, 300L, 60L, new BigDecimal("1.000000")),
                new PurposeCostAggregate("MODULE_SUMMARY", 1L, 1L, 100L, 20L, new BigDecimal("0.500000")),
                new PurposeCostAggregate("REPO_SUMMARY", 1L, 1L, 100L, 20L, new BigDecimal("0.500000")),
                new PurposeCostAggregate("EMBEDDING", 10L, 10L, 1000L, 0L, new BigDecimal("0.200000")),
                new PurposeCostAggregate("QUERY_EMBEDDING", 4L, 4L, 400L, 0L, new BigDecimal("0.040000")),
                new PurposeCostAggregate("GENERATION", 4L, 4L, 400L, 200L, new BigDecimal("0.800000"))));
        when(llmCallLogRepository.aggregateByModel(null)).thenReturn(List.of());
        when(learningMaterialRepository.count()).thenReturn(4L);
        when(repositoryRepository.count()).thenReturn(2L);

        CostReportResponse response = costReportService.buildGlobalReport();

        assertThat(response.repositoryId()).isNull();
        assertThat(response.repositoryCount()).isEqualTo(2L);
        assertThat(response.indexing().calls()).isEqualTo(15L); // 3+1+1+10
        assertThat(response.indexing().costUsd()).isEqualByComparingTo("2.200000");
        assertThat(response.generation().calls()).isEqualTo(8L); // 4+4
        assertThat(response.generation().costUsd()).isEqualByComparingTo("0.840000");
        // avg generation cost per material = 0.840000 / 4 materials
        assertThat(response.avgGenerationCostPerMaterialUsd()).isEqualByComparingTo("0.210000");
        assertThat(response.totalCalls()).isEqualTo(23L);
        assertThat(response.totalEstimatedCostUsd()).isEqualByComparingTo("3.040000");
        assertThat(response.unpricedCallCount()).isZero();
    }

    @Test
    void avgGenerationCostPerMaterialIsNullWhenThereAreNoMaterialsYetInsteadOfDividingByZero() {
        when(llmCallLogRepository.aggregateByPurpose(null)).thenReturn(List.of(
                new PurposeCostAggregate("GENERATION", 1L, 1L, 100L, 50L, new BigDecimal("0.100000"))));
        when(llmCallLogRepository.aggregateByModel(null)).thenReturn(List.of());
        when(learningMaterialRepository.count()).thenReturn(0L);
        when(repositoryRepository.count()).thenReturn(1L);

        CostReportResponse response = costReportService.buildGlobalReport();

        assertThat(response.materialCount()).isZero();
        assertThat(response.avgGenerationCostPerMaterialUsd()).isNull();
    }

    @Test
    void anUnclassifiedPurposeAppearsInByPurposeButIsExcludedFromBothBuckets() {
        when(llmCallLogRepository.aggregateByPurpose(null)).thenReturn(List.of(
                new PurposeCostAggregate("UNKNOWN_FUTURE_PURPOSE", 2L, 2L, 200L, 40L, new BigDecimal("0.300000"))));
        when(llmCallLogRepository.aggregateByModel(null)).thenReturn(List.of());
        when(learningMaterialRepository.count()).thenReturn(1L);
        when(repositoryRepository.count()).thenReturn(1L);

        CostReportResponse response = costReportService.buildGlobalReport();

        assertThat(response.byPurpose()).hasSize(1);
        assertThat(response.byPurpose().get(0).purpose()).isEqualTo("UNKNOWN_FUTURE_PURPOSE");
        assertThat(response.indexing().calls()).isZero();
        assertThat(response.indexing().costUsd()).isNull();
        assertThat(response.generation().calls()).isZero();
        assertThat(response.generation().costUsd()).isNull();
        // Still counted in the overall total even though it belongs to neither bucket.
        assertThat(response.totalCalls()).isEqualTo(2L);
        assertThat(response.totalEstimatedCostUsd()).isEqualByComparingTo("0.300000");
    }

    @Test
    void whenEveryCallIsUnpricedTotalCostIsNullAndUnpricedCountEqualsTotalCalls() {
        when(llmCallLogRepository.aggregateByPurpose(null)).thenReturn(List.of(
                new PurposeCostAggregate("EMBEDDING", 5L, 0L, 500L, 0L, null)));
        when(llmCallLogRepository.aggregateByModel(null)).thenReturn(List.of());
        when(learningMaterialRepository.count()).thenReturn(0L);
        when(repositoryRepository.count()).thenReturn(1L);

        CostReportResponse response = costReportService.buildGlobalReport();

        assertThat(response.totalEstimatedCostUsd()).isNull();
        assertThat(response.unpricedCallCount()).isEqualTo(5L);
        assertThat(response.totalCalls()).isEqualTo(5L);
    }

    @Test
    void repositoryReportScopesToThatRepositoryAndOmitsRepositoryCount() {
        when(repositoryRepository.existsById(7L)).thenReturn(true);
        when(llmCallLogRepository.aggregateByPurpose(7L)).thenReturn(List.of(
                new PurposeCostAggregate("GENERATION", 1L, 1L, 100L, 50L, new BigDecimal("0.100000"))));
        when(llmCallLogRepository.aggregateByModel(7L)).thenReturn(List.of());
        when(learningMaterialRepository.countByRepositoryId(7L)).thenReturn(1L);

        CostReportResponse response = costReportService.buildRepositoryReport(7L);

        assertThat(response.repositoryId()).isEqualTo(7L);
        assertThat(response.repositoryCount()).isNull();
        assertThat(response.materialCount()).isEqualTo(1L);
        assertThat(response.avgGenerationCostPerMaterialUsd()).isEqualByComparingTo("0.100000");
    }

    @Test
    void repositoryReportOnAnUnknownRepositoryThrowsNotFoundWithoutQueryingAggregates() {
        when(repositoryRepository.existsById(999L)).thenReturn(false);

        assertThatThrownBy(() -> costReportService.buildRepositoryReport(999L))
                .isInstanceOf(RepositoryNotFoundException.class);
    }

    @Test
    void globalReportOnACompletelyEmptyDatasetReturnsZeroedFieldsWithoutException() {
        when(llmCallLogRepository.aggregateByPurpose(null)).thenReturn(List.of());
        when(llmCallLogRepository.aggregateByModel(null)).thenReturn(List.of());
        when(learningMaterialRepository.count()).thenReturn(0L);
        when(repositoryRepository.count()).thenReturn(0L);

        CostReportResponse response = costReportService.buildGlobalReport();

        assertThat(response.totalCalls()).isZero();
        assertThat(response.totalEstimatedCostUsd()).isNull();
        assertThat(response.unpricedCallCount()).isZero();
        assertThat(response.byPurpose()).isEmpty();
        assertThat(response.byModel()).isEmpty();
        assertThat(response.indexing().calls()).isZero();
        assertThat(response.indexing().costUsd()).isNull();
        assertThat(response.generation().calls()).isZero();
        assertThat(response.generation().costUsd()).isNull();
        assertThat(response.materialCount()).isZero();
        assertThat(response.avgGenerationCostPerMaterialUsd()).isNull();
        assertThat(response.repositoryCount()).isZero();
    }

    @Test
    void repositoryReportOnACompletelyEmptyDatasetReturnsZeroedFieldsWithoutException() {
        when(repositoryRepository.existsById(42L)).thenReturn(true);
        when(llmCallLogRepository.aggregateByPurpose(42L)).thenReturn(List.of());
        when(llmCallLogRepository.aggregateByModel(42L)).thenReturn(List.of());
        when(learningMaterialRepository.countByRepositoryId(42L)).thenReturn(0L);

        CostReportResponse response = costReportService.buildRepositoryReport(42L);

        assertThat(response.repositoryId()).isEqualTo(42L);
        assertThat(response.repositoryCount()).isNull();
        assertThat(response.totalCalls()).isZero();
        assertThat(response.totalEstimatedCostUsd()).isNull();
        assertThat(response.byPurpose()).isEmpty();
        assertThat(response.byModel()).isEmpty();
        assertThat(response.materialCount()).isZero();
        assertThat(response.avgGenerationCostPerMaterialUsd()).isNull();
    }

    @Test
    void avgGenerationCostPerMaterialIsNullWhenThereAreMaterialsButNoGenerationCostYet() {
        // averagePerMaterial's guard is `materialCount == 0 || generationCostUsd == null`.
        // The other tests around materialCount == 0 only exercise the first half; this one
        // exercises the second half in isolation (materialCount > 0, generation bucket has
        // no cost because only indexing purposes have been logged so far).
        when(llmCallLogRepository.aggregateByPurpose(null)).thenReturn(List.of(
                new PurposeCostAggregate("FILE_SUMMARY", 1L, 1L, 100L, 20L, new BigDecimal("0.100000"))));
        when(llmCallLogRepository.aggregateByModel(null)).thenReturn(List.of());
        when(learningMaterialRepository.count()).thenReturn(3L);
        when(repositoryRepository.count()).thenReturn(1L);

        CostReportResponse response = costReportService.buildGlobalReport();

        assertThat(response.materialCount()).isEqualTo(3L);
        assertThat(response.generation().costUsd()).isNull();
        assertThat(response.avgGenerationCostPerMaterialUsd()).isNull();
    }

    @Test
    void avgGenerationCostPerMaterialIsNullOnARepositoryScopedReportEvenWhenGenerationCallsExist() {
        // Distinct from the completely-empty case above: here the repository *does* have
        // priced generation calls (a non-null generation bucket cost), but no learning
        // material has been persisted yet -- design doc §⑥.2's "생성 호출은 있는데 material이
        // 0인 불일치" case, exercised on the repository-scoped path (not just global).
        when(repositoryRepository.existsById(9L)).thenReturn(true);
        when(llmCallLogRepository.aggregateByPurpose(9L)).thenReturn(List.of(
                new PurposeCostAggregate("GENERATION", 2L, 2L, 200L, 100L, new BigDecimal("0.200000"))));
        when(llmCallLogRepository.aggregateByModel(9L)).thenReturn(List.of());
        when(learningMaterialRepository.countByRepositoryId(9L)).thenReturn(0L);

        CostReportResponse response = costReportService.buildRepositoryReport(9L);

        assertThat(response.generation().calls()).isEqualTo(2L);
        assertThat(response.generation().costUsd()).isEqualByComparingTo("0.200000");
        assertThat(response.materialCount()).isZero();
        assertThat(response.avgGenerationCostPerMaterialUsd()).isNull();
    }

    @Test
    void unpricedCallCountSumsAcrossMultiplePurposesNotJustFromASinglePurpose() {
        // FILE_SUMMARY has 1 unpriced call (3 calls, 2 priced) and GENERATION is entirely
        // unpriced (2 calls, 0 priced). The service must sum pricedCalls across *all* rows
        // before subtracting from totalCalls -- a bug that only derives the unpriced count
        // from one row (or overwrites instead of accumulating) would not be caught by the
        // existing single-purpose "all unpriced" test.
        when(llmCallLogRepository.aggregateByPurpose(null)).thenReturn(List.of(
                new PurposeCostAggregate("FILE_SUMMARY", 3L, 2L, 300L, 60L, new BigDecimal("1.000000")),
                new PurposeCostAggregate("GENERATION", 2L, 0L, 200L, 100L, null)));
        when(llmCallLogRepository.aggregateByModel(null)).thenReturn(List.of());
        when(learningMaterialRepository.count()).thenReturn(1L);
        when(repositoryRepository.count()).thenReturn(1L);

        CostReportResponse response = costReportService.buildGlobalReport();

        assertThat(response.totalCalls()).isEqualTo(5L);
        assertThat(response.unpricedCallCount()).isEqualTo(3L); // (3-2) + (2-0)
        assertThat(response.totalEstimatedCostUsd()).isEqualByComparingTo("1.000000");
    }

    @Test
    void featureExtractionPurposeIsClassifiedIntoTheIndexingBucketNotGeneration() {
        // Regression case for design doc week6-feature-sections.md §②E: FEATURE_EXTRACTION
        // fires from the indexing pipeline (or its lazy backfill counterpart), so it must
        // land in the same bucket as FILE_SUMMARY/MODULE_SUMMARY/REPO_SUMMARY/EMBEDDING, not
        // alongside QUERY_EMBEDDING/GENERATION.
        when(llmCallLogRepository.aggregateByPurpose(null)).thenReturn(List.of(
                new PurposeCostAggregate("REPO_SUMMARY", 1L, 1L, 100L, 20L, new BigDecimal("0.500000")),
                new PurposeCostAggregate("FEATURE_EXTRACTION", 1L, 1L, 90L, 30L, new BigDecimal("0.300000"))));
        when(llmCallLogRepository.aggregateByModel(null)).thenReturn(List.of());
        when(learningMaterialRepository.count()).thenReturn(0L);
        when(repositoryRepository.count()).thenReturn(1L);

        CostReportResponse response = costReportService.buildGlobalReport();

        assertThat(response.indexing().purposes()).containsExactlyInAnyOrder("REPO_SUMMARY", "FEATURE_EXTRACTION");
        assertThat(response.indexing().calls()).isEqualTo(2L);
        assertThat(response.indexing().costUsd()).isEqualByComparingTo("0.800000");
        assertThat(response.generation().calls()).isZero();
        assertThat(response.generation().costUsd()).isNull();
    }

    @Test
    void failedSuffixedPurposesAreClassifiedIntoTheFailedBucketNotIndexingOrGeneration() {
        // design doc cost-report-failed-bucket.md §②B/⑥.1 -- the two purposes
        // MaterialWriter.writeFailedCallLogs actually writes today must land only in
        // `failed`, never in the exact-match indexing/generation buckets.
        when(llmCallLogRepository.aggregateByPurpose(null)).thenReturn(List.of(
                new PurposeCostAggregate("QUERY_EMBEDDING", 2L, 2L, 200L, 0L, new BigDecimal("0.020000")),
                new PurposeCostAggregate("QUERY_EMBEDDING_FAILED", 1L, 1L, 100L, 0L, new BigDecimal("0.010000")),
                new PurposeCostAggregate("GENERATION_FAILED", 1L, 1L, 500L, 100L, new BigDecimal("0.150000"))));
        when(llmCallLogRepository.aggregateByModel(null)).thenReturn(List.of());
        when(learningMaterialRepository.count()).thenReturn(0L);
        when(repositoryRepository.count()).thenReturn(1L);

        CostReportResponse response = costReportService.buildGlobalReport();

        assertThat(response.failed().purposes())
                .containsExactlyInAnyOrder("QUERY_EMBEDDING_FAILED", "GENERATION_FAILED");
        assertThat(response.failed().calls()).isEqualTo(2L);
        assertThat(response.failed().costUsd()).isEqualByComparingTo("0.160000");
        // Successful QUERY_EMBEDDING must stay in generation, not bleed into failed.
        assertThat(response.generation().purposes()).containsExactly("QUERY_EMBEDDING");
        assertThat(response.generation().calls()).isEqualTo(2L);
        assertThat(response.indexing().calls()).isZero();
        // totalEstimatedCostUsd already included _FAILED rows before this change too.
        assertThat(response.totalEstimatedCostUsd()).isEqualByComparingTo("0.180000");
    }

    @Test
    void anArbitraryFutureFailedSuffixPurposeJoinsTheFailedBucketBySuffixNotAnExplicitSet() {
        // design doc §③.2 -- proves the classifier is String::endsWith, not a hardcoded
        // Set<String> of today's two known *_FAILED literals. Simulates a hypothetical
        // future Haiku indexing failure purpose (docs/backlog.md's existing follow-up item)
        // that CostReportService was never explicitly told about.
        when(llmCallLogRepository.aggregateByPurpose(null)).thenReturn(List.of(
                new PurposeCostAggregate("FILE_SUMMARY_FAILED", 3L, 3L, 300L, 0L, new BigDecimal("0.030000"))));
        when(llmCallLogRepository.aggregateByModel(null)).thenReturn(List.of());
        when(learningMaterialRepository.count()).thenReturn(0L);
        when(repositoryRepository.count()).thenReturn(1L);

        CostReportResponse response = costReportService.buildGlobalReport();

        assertThat(response.failed().purposes()).containsExactly("FILE_SUMMARY_FAILED");
        assertThat(response.failed().calls()).isEqualTo(3L);
        assertThat(response.indexing().calls()).isZero(); // not accidentally caught by INDEXING_PURPOSES
    }

    @Test
    void indexingGenerationAndFailedBucketsArePairwiseDisjointAndSumToTheGrandTotal() {
        // qa-tester gap-close (audit item ⑤e) -- none of the existing failed-bucket tests
        // exercised all three buckets simultaneously non-empty, so a classification bug
        // that leaked a row into two buckets at once (double-counted in the sum) or into
        // no bucket at all (silently dropped from the sum) would not have been caught.
        // Mixes one exact-match indexing purpose, one exact-match generation purpose, and
        // one *_FAILED purpose derived from an indexing-side literal (FILE_SUMMARY_FAILED)
        // to also confirm a failed suffix never falls into indexing by prefix coincidence.
        when(llmCallLogRepository.aggregateByPurpose(null)).thenReturn(List.of(
                new PurposeCostAggregate("FILE_SUMMARY", 3L, 3L, 300L, 60L, new BigDecimal("1.000000")),
                new PurposeCostAggregate("GENERATION", 2L, 2L, 200L, 100L, new BigDecimal("0.400000")),
                new PurposeCostAggregate("FILE_SUMMARY_FAILED", 1L, 1L, 100L, 0L, new BigDecimal("0.050000"))));
        when(llmCallLogRepository.aggregateByModel(null)).thenReturn(List.of());
        when(learningMaterialRepository.count()).thenReturn(2L);
        when(repositoryRepository.count()).thenReturn(1L);

        CostReportResponse response = costReportService.buildGlobalReport();

        assertThat(response.indexing().purposes()).containsExactly("FILE_SUMMARY");
        assertThat(response.indexing().calls()).isEqualTo(3L);
        assertThat(response.generation().purposes()).containsExactly("GENERATION");
        assertThat(response.generation().calls()).isEqualTo(2L);
        assertThat(response.failed().purposes()).containsExactly("FILE_SUMMARY_FAILED");
        assertThat(response.failed().calls()).isEqualTo(1L);

        long bucketedCalls = response.indexing().calls() + response.generation().calls() + response.failed().calls();
        BigDecimal bucketedCost = response.indexing().costUsd()
                .add(response.generation().costUsd())
                .add(response.failed().costUsd());
        assertThat(bucketedCalls).isEqualTo(response.totalCalls());
        assertThat(bucketedCost).isEqualByComparingTo(response.totalEstimatedCostUsd());
    }

    @Test
    void failedBucketIsEmptyNotNullWhenNoFailedCallsHaveEverBeenLogged() {
        when(llmCallLogRepository.aggregateByPurpose(null)).thenReturn(List.of(
                new PurposeCostAggregate("GENERATION", 1L, 1L, 100L, 50L, new BigDecimal("0.100000"))));
        when(llmCallLogRepository.aggregateByModel(null)).thenReturn(List.of());
        when(learningMaterialRepository.count()).thenReturn(1L);
        when(repositoryRepository.count()).thenReturn(1L);

        CostReportResponse response = costReportService.buildGlobalReport();

        assertThat(response.failed().purposes()).isEmpty();
        assertThat(response.failed().calls()).isZero();
        assertThat(response.failed().costUsd()).isNull();
    }

    @Test
    void byModelIsPassedThroughAsModelCostItems() {
        when(llmCallLogRepository.aggregateByPurpose(null)).thenReturn(List.of());
        when(llmCallLogRepository.aggregateByModel(null)).thenReturn(List.of(
                new ModelCostAggregate("claude-sonnet-5", 3L, new BigDecimal("0.900000"))));
        when(learningMaterialRepository.count()).thenReturn(0L);
        when(repositoryRepository.count()).thenReturn(0L);

        CostReportResponse response = costReportService.buildGlobalReport();

        assertThat(response.byModel()).hasSize(1);
        assertThat(response.byModel().get(0).model()).isEqualTo("claude-sonnet-5");
        assertThat(response.byModel().get(0).calls()).isEqualTo(3L);
        assertThat(response.byModel().get(0).costUsd()).isEqualByComparingTo("0.900000");
    }
}
