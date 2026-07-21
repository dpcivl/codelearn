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
        long materialCount,
        BigDecimal avgGenerationCostPerMaterialUsd) {
}
