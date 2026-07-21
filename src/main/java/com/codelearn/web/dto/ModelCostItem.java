package com.codelearn.web.dto;

import java.math.BigDecimal;

/** One model's row in {@link CostReportResponse#byModel()} (design doc week6-cost-report.md §2/⑦). */
public record ModelCostItem(String model, long calls, BigDecimal costUsd) {
}
