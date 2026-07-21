package com.codelearn.web.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * Shared response shape for {@code GET /reports/cost} (global) and
 * {@code GET /repositories/{id}/cost} (single-repository) — design doc
 * week6-cost-report.md §2 "두 엔드포인트가 같은 응답 스키마를 공유". Scope is distinguished
 * by {@code repositoryId} ({@code null} for the global report) and {@code repositoryCount}
 * ({@code null} for a single-repository report, since "how many repositories" is
 * meaningless once already scoped to one).
 *
 * <p>All monetary/count fields are read from {@code llm_call_log.estimated_cost}, an
 * approximation, never an actual vendor invoice (design doc §④): it can over-estimate
 * (prompt-cache hits are billed at the cheaper cache-read rate but priced here at the full
 * input rate) or omit calls entirely (unpriced models, pre-Week-4c rows — surfaced via
 * {@code unpricedCallCount} rather than silently folded into {@code totalEstimatedCostUsd}
 * as zero).
 *
 * <p>{@code failed} (design doc cost-report-failed-bucket.md §②B) is cost that was spent
 * but produced no usable {@code learning_material} — every {@code llm_call_log} row whose
 * purpose ends in {@code _FAILED} (the convention {@code MaterialWriter.writeFailedCallLogs}
 * writes for a generation request that failed after at least one billed call). Disjoint
 * from {@code indexing}/{@code generation}, which only match successful-purpose literals
 * exactly. Already folded into {@code totalEstimatedCostUsd} (unchanged by this field's
 * addition) — {@code failed} exists purely to break that total back out so "money spent
 * with nothing to show for it" is visible on its own instead of hiding inside the grand
 * total.
 */
public record CostReportResponse(
        Long repositoryId,
        Long repositoryCount,
        long totalCalls,
        BigDecimal totalEstimatedCostUsd,
        long unpricedCallCount,
        List<PurposeCostItem> byPurpose,
        List<ModelCostItem> byModel,
        CostBucket indexing,
        CostBucket generation,
        CostBucket failed,
        long materialCount,
        BigDecimal avgGenerationCostPerMaterialUsd) {
}
