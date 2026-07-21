package com.codelearn.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Design doc week6-cost-report.md §⑥.1: the GROUP BY/SUM/COUNT aggregation and the
 * repository-scope filter must round-trip through real Postgres, not a mock. No LLM/HTTP
 * calls — every {@link LlmCallLog} row here is a hand-built fixture.
 *
 * <p>The Testcontainers Postgres instance is shared across the whole test suite (same
 * pattern {@code CodeChunkRepositoryTest}/{@code GenerationServiceTest} already rely on:
 * scope every query to freshly created ids rather than assuming a clean table). The
 * {@code repositoryId != null} tests get that isolation for free by scoping to a brand-new
 * repository id. The {@code repositoryId == null} (global) tests have no repository to
 * scope by, so instead they use a purpose/model label unique to that one test run
 * (nanoTime-suffixed) — since {@code GROUP BY} partitions strictly by that label, no other
 * test in the suite can ever contribute to the same group.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LlmCallLogRepositoryTest {

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private LlmCallLogRepository llmCallLogRepository;

    @Test
    void aggregateByPurposeGroupsCountsTokensAndCostsPerPurpose() {
        Repository repository = newRepository("purpose-agg");
        String fileSummaryPurpose = uniqueLabel("FILE_SUMMARY");
        String generationPurpose = uniqueLabel("GENERATION");
        save(repository, "claude-haiku-4-5-20251001", 100, 20, "1.500000", fileSummaryPurpose);
        save(repository, "claude-haiku-4-5-20251001", 200, 40, "2.500000", fileSummaryPurpose);
        save(repository, "claude-sonnet-5", 50, 10, "0.500000", generationPurpose);

        List<PurposeCostAggregate> result = llmCallLogRepository.aggregateByPurpose(null);

        PurposeCostAggregate fileSummary = byPurpose(result, fileSummaryPurpose);
        assertThat(fileSummary.calls()).isEqualTo(2L);
        assertThat(fileSummary.pricedCalls()).isEqualTo(2L);
        assertThat(fileSummary.inputTokens()).isEqualTo(300L);
        assertThat(fileSummary.outputTokens()).isEqualTo(60L);
        assertThat(fileSummary.costUsd()).isEqualByComparingTo("4.000000");

        PurposeCostAggregate generation = byPurpose(result, generationPurpose);
        assertThat(generation.calls()).isEqualTo(1L);
        assertThat(generation.costUsd()).isEqualByComparingTo("0.500000");
    }

    @Test
    void aggregateByPurposeCountsUnpricedRowsSeparatelyAndSumIgnoresNulls() {
        Repository repository = newRepository("unpriced");
        String purpose = uniqueLabel("EMBEDDING");
        save(repository, "claude-haiku-4-5-20251001", 100, 20, "1.000000", purpose);
        save(repository, "some-unpriced-model", 100, null, null, purpose);

        PurposeCostAggregate embedding = byPurpose(llmCallLogRepository.aggregateByPurpose(null), purpose);

        assertThat(embedding.calls()).isEqualTo(2L);
        assertThat(embedding.pricedCalls()).isEqualTo(1L);
        // SUM ignores the NULL row rather than treating it as zero.
        assertThat(embedding.costUsd()).isEqualByComparingTo("1.000000");
    }

    @Test
    void aggregateByPurposeReturnsNullCostWhenEveryRowInTheGroupIsUnpriced() {
        Repository repository = newRepository("all-unpriced");
        String purpose = uniqueLabel("EMBEDDING");
        save(repository, "some-unpriced-model", 100, null, null, purpose);

        PurposeCostAggregate embedding = byPurpose(llmCallLogRepository.aggregateByPurpose(null), purpose);

        assertThat(embedding.pricedCalls()).isZero();
        assertThat(embedding.costUsd()).isNull();
    }

    @Test
    void aggregateByPurposeScopedToARepositoryExcludesOtherRepositories() {
        Repository repositoryA = newRepository("scope-a");
        Repository repositoryB = newRepository("scope-b");
        save(repositoryA, "claude-haiku-4-5-20251001", 100, 20, "1.000000", "FILE_SUMMARY");
        save(repositoryB, "claude-haiku-4-5-20251001", 999, 999, "9.000000", "FILE_SUMMARY");

        List<PurposeCostAggregate> result = llmCallLogRepository.aggregateByPurpose(repositoryA.getId());

        assertThat(result).hasSize(1);
        assertThat(result.get(0).calls()).isEqualTo(1L);
        assertThat(result.get(0).costUsd()).isEqualByComparingTo("1.000000");
    }

    @Test
    void aggregateByPurposeOnARepositoryWithNoCallsReturnsAnEmptyList() {
        Repository repository = newRepository("empty");

        List<PurposeCostAggregate> result = llmCallLogRepository.aggregateByPurpose(repository.getId());

        assertThat(result).isEmpty();
    }

    @Test
    void aggregateByModelGroupsCountsAndCostsPerModel() {
        Repository repository = newRepository("model-agg");
        String haikuModel = uniqueLabel("claude-haiku-4-5-20251001");
        save(repository, haikuModel, 100, 20, "1.000000", "FILE_SUMMARY");
        save(repository, haikuModel, 100, 20, "1.000000", "MODULE_SUMMARY");
        save(repository, "claude-sonnet-5", 50, 10, "0.500000", "GENERATION");

        List<ModelCostAggregate> result = llmCallLogRepository.aggregateByModel(null);

        ModelCostAggregate haiku = byModel(result, haikuModel);
        assertThat(haiku.calls()).isEqualTo(2L);
        assertThat(haiku.costUsd()).isEqualByComparingTo("2.000000");
    }

    @Test
    void aggregateByModelOnARepositoryWithNoCallsReturnsAnEmptyList() {
        Repository repository = newRepository("model-empty");

        List<ModelCostAggregate> result = llmCallLogRepository.aggregateByModel(repository.getId());

        assertThat(result).isEmpty();
    }

    @Test
    void aggregateByPurposeSumsLargeTokenCountsAndCostsWithoutOverflowOrTruncation() {
        Repository repository = newRepository("large-sums");
        String purpose = uniqueLabel("GENERATION");
        // Each row sits at the practical max a single row can hold (NUMERIC(10,6)'s own max
        // is 9999.999999; ~2_000_000_000 is near int4's ~2.147B max) -- the point of this
        // test is that the *aggregate* (SUM across rows) is not bound by a single column's
        // own width/precision.
        save(repository, "claude-sonnet-5", 2_000_000_000, 2_000_000_000, "9999.999999", purpose);
        save(repository, "claude-sonnet-5", 2_000_000_000, 2_000_000_000, "9999.999999", purpose);

        PurposeCostAggregate result = byPurpose(llmCallLogRepository.aggregateByPurpose(repository.getId()), purpose);

        // 4_000_000_000 overflows a 32-bit int (max ~2.147B) -- this would fail loudly (wrap
        // to a negative number) if the SUM were ever mapped back to Integer/int4 instead of
        // Long/bigint.
        assertThat(result.inputTokens()).isEqualTo(4_000_000_000L);
        assertThat(result.outputTokens()).isEqualTo(4_000_000_000L);
        // 19999.999998 exceeds a single NUMERIC(10,6) column's own max (9999.999999) -- SUM
        // at the DB level is not constrained by the width of the values being summed.
        assertThat(result.costUsd()).isEqualByComparingTo("19999.999998");
    }

    @Test
    void aggregateByModelScopedToARepositoryExcludesOtherRepositories() {
        Repository repositoryA = newRepository("model-scope-a");
        Repository repositoryB = newRepository("model-scope-b");
        save(repositoryA, "claude-sonnet-5", 50, 10, "0.500000", "GENERATION");
        save(repositoryB, "claude-sonnet-5", 999, 999, "9.000000", "GENERATION");

        List<ModelCostAggregate> result = llmCallLogRepository.aggregateByModel(repositoryA.getId());

        assertThat(result).hasSize(1);
        assertThat(result.get(0).costUsd()).isEqualByComparingTo("0.500000");
    }

    // --- Week 6 progress endpoint: findMaxCreatedAtByRepositoryId (design doc
    // week6-indexing-status.md §⑥.3) ---

    @Test
    void findMaxCreatedAtByRepositoryIdReturnsEmptyWhenNoCallsAreLogged() {
        Repository repository = newRepository("heartbeat-empty");

        java.util.Optional<java.time.OffsetDateTime> result =
                llmCallLogRepository.findMaxCreatedAtByRepositoryId(repository.getId());

        assertThat(result).isEmpty();
    }

    @Test
    void findMaxCreatedAtByRepositoryIdReturnsTheLatestTimestampAcrossPurposes() {
        Repository repository = newRepository("heartbeat-latest");
        save(repository, "claude-haiku-4-5-20251001", 100, 20, "1.000000", "FILE_SUMMARY");
        save(repository, "voyage-code-3", 50, null, null, "EMBEDDING");

        java.util.Optional<java.time.OffsetDateTime> result =
                llmCallLogRepository.findMaxCreatedAtByRepositoryId(repository.getId());

        // Both rows are written in this test method a moment apart -- just prove a
        // non-empty, recent value comes back (created_at is DB-assigned, not settable
        // from this fixture), not an exact timestamp.
        assertThat(result).isPresent();
        assertThat(result.get()).isAfter(java.time.OffsetDateTime.now().minusMinutes(1));
    }

    @Test
    void findMaxCreatedAtByRepositoryIdExcludesOtherRepositories() {
        Repository repositoryA = newRepository("heartbeat-scope-a");
        Repository repositoryB = newRepository("heartbeat-scope-b");
        save(repositoryB, "claude-haiku-4-5-20251001", 100, 20, "1.000000", "FILE_SUMMARY");

        java.util.Optional<java.time.OffsetDateTime> result =
                llmCallLogRepository.findMaxCreatedAtByRepositoryId(repositoryA.getId());

        assertThat(result).isEmpty();
    }

    private Repository newRepository(String identifierSuffix) {
        return repositoryRepository.save(new Repository(
                "local:llm-call-log-repo-test-" + identifierSuffix + "-" + System.nanoTime(), RepositoryStatus.READY));
    }

    private void save(Repository repository, String model, Integer inputTokens, Integer outputTokens,
                       String estimatedCost, String purpose) {
        BigDecimal cost = estimatedCost == null ? null : new BigDecimal(estimatedCost);
        llmCallLogRepository.save(new LlmCallLog(repository, model, inputTokens, outputTokens, cost, purpose));
    }

    /** A label guaranteed unique to this one test invocation, for GROUP BY isolation in global-scope assertions. */
    private static String uniqueLabel(String prefix) {
        return prefix + "-" + System.nanoTime();
    }

    private static PurposeCostAggregate byPurpose(List<PurposeCostAggregate> result, String purpose) {
        return result.stream().filter(a -> a.purpose().equals(purpose)).findFirst()
                .orElseThrow(() -> new AssertionError("no aggregate for purpose " + purpose));
    }

    private static ModelCostAggregate byModel(List<ModelCostAggregate> result, String model) {
        return result.stream().filter(a -> a.model().equals(model)).findFirst()
                .orElseThrow(() -> new AssertionError("no aggregate for model " + model));
    }
}
