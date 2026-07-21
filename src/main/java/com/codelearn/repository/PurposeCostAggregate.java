package com.codelearn.repository;

import java.math.BigDecimal;

/**
 * One row of {@link LlmCallLogRepository#aggregateByPurpose}'s {@code GROUP BY purpose}
 * result (design doc week6-cost-report.md §2, "Query design"). {@code calls} counts every
 * row for that purpose regardless of pricing; {@code pricedCalls} counts only the rows
 * where {@code estimated_cost} is non-null — {@code calls - pricedCalls} is the unpriced
 * count, derived in {@code service.CostReportService} without a second query.
 *
 * <p>{@code costUsd} is {@code null} when every row in the group has a null
 * {@code estimated_cost} (SQL {@code SUM} over all-NULL is NULL) — the same "unknown, not
 * zero" contract {@link com.codelearn.llm.LlmCostCalculator} already uses.
 */
public record PurposeCostAggregate(
        String purpose,
        Long calls,
        Long pricedCalls,
        Long inputTokens,
        Long outputTokens,
        BigDecimal costUsd) {
}
