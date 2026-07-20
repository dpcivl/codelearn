package com.codelearn.service;

import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.ModuleSummary;
import com.codelearn.domain.Repository;
import com.codelearn.llm.LlmCostCalculator;
import com.codelearn.llm.SummaryResult;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.ModuleSummaryRepository;
import com.codelearn.repository.RepositoryRepository;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * DB-only writes for the Week 3 hierarchical summary pass (module + repository levels),
 * kept in a separate bean for the same reason as {@link FileIndexWriter}/
 * {@link EmbeddingIndexWriter} (design §2.d/R9): the slow Haiku network call always
 * happens in the caller ({@link IndexingService}) before any of these
 * {@code @Transactional} methods are invoked.
 */
@Service
public class HierarchicalSummaryIndexWriter {

    private final ModuleSummaryRepository moduleSummaryRepository;
    private final RepositoryRepository repositoryRepository;
    private final LlmCallLogRepository llmCallLogRepository;
    private final LlmCostCalculator llmCostCalculator;

    public HierarchicalSummaryIndexWriter(ModuleSummaryRepository moduleSummaryRepository,
                                           RepositoryRepository repositoryRepository,
                                           LlmCallLogRepository llmCallLogRepository,
                                           LlmCostCalculator llmCostCalculator) {
        this.moduleSummaryRepository = moduleSummaryRepository;
        this.repositoryRepository = repositoryRepository;
        this.llmCallLogRepository = llmCallLogRepository;
        this.llmCostCalculator = llmCostCalculator;
    }

    /** Upserts one module's summary (unique on repository_id + module_path) and logs the call. */
    @Transactional
    public void writeModuleSummary(Repository repository, String modulePath, SummaryResult summary) {
        ModuleSummary existing = moduleSummaryRepository
                .findByRepositoryIdAndModulePath(repository.getId(), modulePath)
                .orElse(null);
        if (existing == null) {
            moduleSummaryRepository.save(new ModuleSummary(
                    repository, modulePath, summary.summaryText(), summary.outputTokens(), summary.model()));
        } else {
            existing.setSummaryText(summary.summaryText());
            existing.setTokenCount(summary.outputTokens());
            existing.setModel(summary.model());
            moduleSummaryRepository.save(existing);
        }
        BigDecimal estimatedCost = llmCostCalculator.estimate(
                summary.model(), summary.inputTokens(), summary.outputTokens());
        llmCallLogRepository.save(new LlmCallLog(
                repository, summary.model(), summary.inputTokens(), summary.outputTokens(),
                estimatedCost, "MODULE_SUMMARY"));
    }

    /** Updates the repository's own repo_summary_* columns (1:1, design §2.e) and logs the call. */
    @Transactional
    public void writeRepositorySummary(Repository repository, SummaryResult summary) {
        repository.setRepoSummaryText(summary.summaryText());
        repository.setRepoSummaryTokenCount(summary.outputTokens());
        repository.setRepoSummaryModel(summary.model());
        repository.setRepoSummaryGeneratedAt(OffsetDateTime.now());
        repositoryRepository.save(repository);
        BigDecimal estimatedCost = llmCostCalculator.estimate(
                summary.model(), summary.inputTokens(), summary.outputTokens());
        llmCallLogRepository.save(new LlmCallLog(
                repository, summary.model(), summary.inputTokens(), summary.outputTokens(),
                estimatedCost, "REPO_SUMMARY"));
    }

    /**
     * Deletes module_summary rows for modules that no longer have any file (design §2.e/R6
     * "orphaned module summary" cleanup — e.g. the last file in a module was deleted).
     */
    @Transactional
    public void deleteOrphanedModuleSummaries(Repository repository, Set<String> currentModulePaths) {
        List<ModuleSummary> existing = moduleSummaryRepository.findByRepositoryId(repository.getId());
        for (ModuleSummary moduleSummary : existing) {
            if (!currentModulePaths.contains(moduleSummary.getModulePath())) {
                moduleSummaryRepository.delete(moduleSummary);
            }
        }
    }

    /**
     * Clears the repository-level repo_summary_* columns (QA-reported bug fix, see
     * IndexingServiceTest#deletingAllFilesLeavesTheRepositorySummaryStale...): once every
     * module_summary row for a repository has been deleted (e.g. all files were removed by
     * a reindex), a previously-generated repo_summary_text would otherwise keep describing
     * modules that no longer exist. The repository itself stays READY (it indexed
     * successfully — it just has nothing to summarize).
     */
    @Transactional
    public void clearRepositorySummary(Repository repository) {
        repository.setRepoSummaryText(null);
        repository.setRepoSummaryTokenCount(null);
        repository.setRepoSummaryModel(null);
        repository.setRepoSummaryGeneratedAt(null);
        repositoryRepository.save(repository);
    }
}
