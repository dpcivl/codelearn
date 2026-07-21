package com.codelearn.service;

import com.codelearn.repository.LearningMaterialRepository;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.ModelCostAggregate;
import com.codelearn.repository.PurposeCostAggregate;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.web.dto.CostBucket;
import com.codelearn.web.dto.CostReportResponse;
import com.codelearn.web.dto.ModelCostItem;
import com.codelearn.web.dto.PurposeCostItem;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import org.springframework.stereotype.Service;

/**
 * Builds {@link CostReportResponse} for both {@code GET /reports/cost} (global) and
 * {@code GET /repositories/{id}/cost} (design doc week6-cost-report.md §2, "컨트롤러/서비스
 * 배치"). Purely a read/aggregate layer — no LLM calls, no writes.
 *
 * <p>Fixed query count per request (design §2, "요청 하나당 쿼리 수: 항상 4개"): purpose
 * aggregation, model aggregation, a material count, and — global scope only — a repository
 * count (repository-scoped requests do an existence check instead). Every other number in
 * the response (bucket totals, unpriced count, average) is derived from the at-most-6-row
 * {@code byPurpose} list in plain Java, not a further query (§2, "별도 SUM 쿼리를 추가하지
 * 않는다").
 */
@Service
public class CostReportService {

    /**
     * purpose literals recorded by the indexing flow (design doc §① table) — repo-scoped,
     * once per (re)index. {@code FEATURE_EXTRACTION} (design doc week6-feature-sections.md
     * §②E) joins this bucket, not {@link #GENERATION_PURPOSES}: it fires from the indexing
     * pipeline (or its lazy backfill counterpart, {@code RepoFeatureService}), never from the
     * material-generation flow.
     */
    private static final Set<String> INDEXING_PURPOSES =
            Set.of("FILE_SUMMARY", "MODULE_SUMMARY", "REPO_SUMMARY", "EMBEDDING", "FEATURE_EXTRACTION");

    /** purpose literals recorded by the generation flow — repeat once per learning material. */
    private static final Set<String> GENERATION_PURPOSES = Set.of("QUERY_EMBEDDING", "GENERATION");

    /**
     * Suffix convention {@code MaterialWriter.writeFailedCallLogs} already writes for a
     * generation request that failed after at least one billed call (design doc
     * generation-failure-handling.md §②C-5, e.g. {@code QUERY_EMBEDDING_FAILED},
     * {@code GENERATION_FAILED}). Matched by suffix rather than an explicit
     * {@code Set<String>} (design doc cost-report-failed-bucket.md §③.2) so a future
     * failure purpose following the same convention (e.g. a Haiku indexing client's
     * {@code FILE_SUMMARY_FAILED}) joins this bucket automatically, without another change
     * here.
     */
    private static final String FAILED_SUFFIX = "_FAILED";

    private static final int AVERAGE_SCALE = 6; // matches llm_call_log.estimated_cost numeric(10,6)

    private final LlmCallLogRepository llmCallLogRepository;
    private final LearningMaterialRepository learningMaterialRepository;
    private final RepositoryRepository repositoryRepository;

    public CostReportService(LlmCallLogRepository llmCallLogRepository,
                              LearningMaterialRepository learningMaterialRepository,
                              RepositoryRepository repositoryRepository) {
        this.llmCallLogRepository = llmCallLogRepository;
        this.learningMaterialRepository = learningMaterialRepository;
        this.repositoryRepository = repositoryRepository;
    }

    /** {@code GET /reports/cost} — aggregated across every repository. */
    public CostReportResponse buildGlobalReport() {
        long materialCount = learningMaterialRepository.count();
        long repositoryCount = repositoryRepository.count();
        return build(null, repositoryCount, materialCount);
    }

    /**
     * {@code GET /repositories/{id}/cost}.
     *
     * @throws RepositoryNotFoundException if no repository with this id exists — mapped to
     *                                      404 by {@code web.ApiExceptionHandler}, same
     *                                      exception {@code RepositoryController} already uses.
     */
    public CostReportResponse buildRepositoryReport(Long repositoryId) {
        if (!repositoryRepository.existsById(repositoryId)) {
            throw new RepositoryNotFoundException(repositoryId);
        }
        long materialCount = learningMaterialRepository.countByRepositoryId(repositoryId);
        return build(repositoryId, null, materialCount);
    }

    private CostReportResponse build(Long repositoryId, Long repositoryCount, long materialCount) {
        List<PurposeCostAggregate> byPurpose = llmCallLogRepository.aggregateByPurpose(repositoryId);
        List<ModelCostAggregate> byModel = llmCallLogRepository.aggregateByModel(repositoryId);

        long totalCalls = 0;
        long pricedCalls = 0;
        BigDecimal totalCost = null;
        for (PurposeCostAggregate aggregate : byPurpose) {
            totalCalls += aggregate.calls();
            pricedCalls += aggregate.pricedCalls();
            totalCost = addNullable(totalCost, aggregate.costUsd());
        }
        long unpricedCallCount = totalCalls - pricedCalls;

        CostBucket indexing = bucketFor(byPurpose, INDEXING_PURPOSES::contains);
        CostBucket generation = bucketFor(byPurpose, GENERATION_PURPOSES::contains);
        // Never overlaps indexing/generation: those two match purposes by exact set
        // membership, so a "*_FAILED" literal (never itself a member of either set) cannot
        // land there too (design doc cost-report-failed-bucket.md §②B).
        CostBucket failed = bucketFor(byPurpose, purpose -> purpose.endsWith(FAILED_SUFFIX));
        BigDecimal avgGenerationCostPerMaterialUsd = averagePerMaterial(generation.costUsd(), materialCount);

        List<PurposeCostItem> purposeItems = byPurpose.stream()
                .map(a -> new PurposeCostItem(a.purpose(), a.calls(), a.inputTokens(), a.outputTokens(), a.costUsd()))
                .toList();
        List<ModelCostItem> modelItems = byModel.stream()
                .map(a -> new ModelCostItem(a.model(), a.calls(), a.costUsd()))
                .toList();

        return new CostReportResponse(repositoryId, repositoryCount, totalCalls, totalCost, unpricedCallCount,
                purposeItems, modelItems, indexing, generation, failed, materialCount, avgGenerationCostPerMaterialUsd);
    }

    /**
     * Sums the purposes {@code classifier} matches out of {@code byPurpose}. A purpose that
     * has never been logged simply does not contribute (§③ 5, "미분류 purpose ... 조용히
     * 제외" — the same tolerance applies here to a classified-but-empty purpose). A single
     * predicate-based method (design doc cost-report-failed-bucket.md §②B/§③.3) rather than
     * a separate exact-match overload plus a suffix-match overload — both the
     * indexing/generation buckets ({@code Set::contains}) and the failed bucket
     * ({@code String::endsWith}) are "does this purpose satisfy some test" with identical
     * accumulation logic, so only the test itself needs to vary per call site.
     */
    private static CostBucket bucketFor(List<PurposeCostAggregate> byPurpose, Predicate<String> classifier) {
        List<String> purposes = new ArrayList<>();
        long calls = 0;
        BigDecimal cost = null;
        for (PurposeCostAggregate aggregate : byPurpose) {
            if (classifier.test(aggregate.purpose())) {
                purposes.add(aggregate.purpose());
                calls += aggregate.calls();
                cost = addNullable(cost, aggregate.costUsd());
            }
        }
        return new CostBucket(purposes, calls, cost);
    }

    /** {@code null} if there is nothing to divide by (zero materials) or nothing priced yet. */
    private static BigDecimal averagePerMaterial(BigDecimal generationCostUsd, long materialCount) {
        if (materialCount == 0 || generationCostUsd == null) {
            return null;
        }
        return generationCostUsd.divide(BigDecimal.valueOf(materialCount), AVERAGE_SCALE, RoundingMode.HALF_UP);
    }

    private static BigDecimal addNullable(BigDecimal a, BigDecimal b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.add(b);
    }
}
