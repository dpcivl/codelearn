package com.codelearn.web.dto;

import java.math.BigDecimal;

/**
 * One purpose's row in {@link CostReportResponse#byPurpose()} (design doc
 * week6-cost-report.md §2/⑦). {@code costUsd} is {@code null} when every call for this
 * purpose is unpriced (see {@link CostReportResponse#unpricedCallCount()}).
 */
public record PurposeCostItem(
        String purpose,
        long calls,
        long inputTokens,
        long outputTokens,
        BigDecimal costUsd) {
}
