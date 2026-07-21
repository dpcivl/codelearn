package com.codelearn.web.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * The "indexing" or "generation" side of the cost narrative (design doc
 * week6-cost-report.md §2, "서사 핵심 숫자"). {@code purposes} lists which of the classified
 * purpose labels actually appear in this report's data (a purpose the repo never called
 * simply does not show up here). {@code costUsd} is {@code null} only when every call in
 * the bucket is unpriced.
 */
public record CostBucket(List<String> purposes, long calls, BigDecimal costUsd) {
}
