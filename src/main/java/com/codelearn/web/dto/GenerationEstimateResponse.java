package com.codelearn.web.dto;

import java.math.BigDecimal;

/**
 * {@code GET /repositories/{id}/generation-estimate} response (design doc
 * generation-cost-estimate.md §②) -- a worst-case, never-exceeded upper bound on what one
 * {@code POST /repositories/{id}/materials} call for this repository would cost, computed
 * entirely from already-stored DB data and config (no LLM/embedding call spent to produce
 * it). Deliberately a separate type from {@link CostReportResponse} (design §③): that DTO
 * is exclusively actual/measured spend (`docs/decisions.md`'s "리포트 = 실측만" rule);
 * this one is a forward-looking projection and must never be mixed into it.
 *
 * @param maxEstimatedCostUsd list-price cost for {@code maxInputTokens}/{@code
 *                             maxOutputTokens} at {@code model}'s pricing, or {@code null}
 *                             if {@code model} has no entry in {@code llm.pricing.models}
 *                             ({@link com.codelearn.llm.LlmCostCalculator}'s existing
 *                             "unknown model = null, never a fabricated number" contract)
 */
public record GenerationEstimateResponse(
        Long repositoryId,
        String model,
        int topK,
        int maxInputTokens,
        int maxOutputTokens,
        BigDecimal maxEstimatedCostUsd) {
}
