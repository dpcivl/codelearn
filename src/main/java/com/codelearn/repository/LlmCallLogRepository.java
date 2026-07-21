package com.codelearn.repository;

import com.codelearn.domain.LlmCallLog;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface LlmCallLogRepository extends JpaRepository<LlmCallLog, Long> {

    /**
     * Week 6 cost report (design doc week6-cost-report.md §2, "Query design — DB-side
     * GROUP BY, N+1 없음"): one GROUP BY per purpose, {@code repositoryId = null} scopes to
     * every repository (global report), a non-null id scopes to that repository only.
     *
     * <p>{@code COUNT(l)} counts every row for that purpose regardless of pricing;
     * {@code COUNT(l.estimatedCost)} counts only priced (non-null cost) rows — the caller
     * derives the unpriced count as {@code calls - pricedCalls} without a second query.
     * {@code SUM(l.estimatedCost)} is SQL-null when every row in the group is unpriced,
     * never a fabricated zero.
     */
    @Query("""
            SELECT new com.codelearn.repository.PurposeCostAggregate(
                l.purpose, COUNT(l), COUNT(l.estimatedCost),
                COALESCE(SUM(l.inputTokens), 0L), COALESCE(SUM(l.outputTokens), 0L),
                SUM(l.estimatedCost))
            FROM LlmCallLog l
            WHERE (:repositoryId IS NULL OR l.repository.id = :repositoryId)
            GROUP BY l.purpose
            ORDER BY l.purpose
            """)
    List<PurposeCostAggregate> aggregateByPurpose(@Param("repositoryId") Long repositoryId);

    /** Same shape as {@link #aggregateByPurpose}, grouped by {@code model} instead. */
    @Query("""
            SELECT new com.codelearn.repository.ModelCostAggregate(
                l.model, COUNT(l), SUM(l.estimatedCost))
            FROM LlmCallLog l
            WHERE (:repositoryId IS NULL OR l.repository.id = :repositoryId)
            GROUP BY l.model
            ORDER BY l.model
            """)
    List<ModelCostAggregate> aggregateByModel(@Param("repositoryId") Long repositoryId);
}
