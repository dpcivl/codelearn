package com.codelearn.repository;

import java.math.BigDecimal;

/**
 * One row of {@link LlmCallLogRepository#aggregateByModel}'s {@code GROUP BY model} result
 * (design doc week6-cost-report.md §2). Same null semantics as {@link PurposeCostAggregate}:
 * {@code costUsd} is {@code null} only when every call for that model is unpriced.
 */
public record ModelCostAggregate(String model, Long calls, BigDecimal costUsd) {
}
