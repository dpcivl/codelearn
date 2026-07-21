package com.codelearn.service;

import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.ModuleSummary;
import com.codelearn.domain.RepoFeature;
import com.codelearn.domain.Repository;
import com.codelearn.llm.ExtractedFeature;
import com.codelearn.llm.FeatureExtractionResult;
import com.codelearn.llm.LlmCostCalculator;
import com.codelearn.llm.LlmUpstreamException;
import com.codelearn.llm.SummaryResult;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.ModuleSummaryRepository;
import com.codelearn.repository.RepoFeatureRepository;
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
    private final RepoFeatureRepository repoFeatureRepository;
    private final LlmCallLogRepository llmCallLogRepository;
    private final LlmCostCalculator llmCostCalculator;

    public HierarchicalSummaryIndexWriter(ModuleSummaryRepository moduleSummaryRepository,
                                           RepositoryRepository repositoryRepository,
                                           RepoFeatureRepository repoFeatureRepository,
                                           LlmCallLogRepository llmCallLogRepository,
                                           LlmCostCalculator llmCostCalculator) {
        this.moduleSummaryRepository = moduleSummaryRepository;
        this.repositoryRepository = repositoryRepository;
        this.repoFeatureRepository = repoFeatureRepository;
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

    /**
     * Always logs the {@code FEATURE_EXTRACTION} call (design doc week6-feature-sections.md
     * §②E) — deliberately separate from {@link #writeRepoFeatures}, since a Haiku call that
     * returned an unparseable/empty JSON array still consumed real tokens and must appear in
     * the cost report (CLAUDE.md §3), even though {@link #writeRepoFeatures} is not called
     * for that outcome.
     *
     * <p><b>Week 6 critical-fix (V6 migration, review week6-feature-sections.md §3):</b> this
     * is also where {@code repository.features_extracted_at} gets stamped. Both call sites
     * ({@link IndexingService#extractAndWriteFeatures} and {@link RepoFeatureService#backfill})
     * only reach this method once {@code featureExtractionClient.extractFeatures(...)} has
     * already returned successfully (it is the very next line after that call, still inside
     * the caller's {@code try}) — so the marker is set exactly when a real response was
     * received, whether or not it parsed into any features. If the call instead throws (network
     * failure, non-2xx, timeout — the request never produced a usable response), this method is
     * never reached and the marker stays null, so the next attempt is allowed to retry. This is
     * the intentional line between "attempted, don't retry" and "never actually completed,
     * retry is fine" (design addendum).
     */
    @Transactional
    public void logFeatureExtractionCall(Repository repository, FeatureExtractionResult result) {
        repository.setFeaturesExtractedAt(OffsetDateTime.now());
        repositoryRepository.save(repository);
        BigDecimal estimatedCost = llmCostCalculator.estimate(
                result.model(), result.inputTokens(), result.outputTokens());
        llmCallLogRepository.save(new LlmCallLog(
                repository, result.model(), result.inputTokens(), result.outputTokens(),
                estimatedCost, "FEATURE_EXTRACTION"));
    }

    /**
     * Replaces every {@code repo_feature} row for this repository with {@code features}
     * (delete-all + insert-all, design §③ 5 — no stable natural key to upsert on). Only ever
     * called when {@code features} is non-empty (design §②E step 2); the caller is
     * responsible for that check, same division of labor as
     * {@link #logFeatureExtractionCall} always running regardless.
     */
    @Transactional
    public void writeRepoFeatures(Repository repository, List<ExtractedFeature> features) {
        repoFeatureRepository.deleteByRepositoryId(repository.getId());
        int order = 0;
        for (ExtractedFeature feature : features) {
            repoFeatureRepository.save(
                    new RepoFeature(repository, feature.label(), feature.description(), order++));
        }
    }

    /**
     * Logs a failed Haiku hierarchical-summary or feature-extraction call (design doc
     * indexing-failure-cost-accounting.md §②E) — no domain-row write, only the
     * {@code llm_call_log} row for the billed usage that call already consumed. Shared by
     * three call sites ({@code IndexingService}'s module-summary catch, its repo-summary
     * catch, and its feature-extraction catch, plus {@link RepoFeatureService#backfill}'s
     * catch): the purpose string ({@code MODULE_SUMMARY_FAILED} / {@code REPO_SUMMARY_FAILED}
     * / {@code FEATURE_EXTRACTION_FAILED}) is read straight off {@code failure} rather than
     * hardcoded here (§③-2's "one method, purpose from the exception" decision — mirrors
     * {@code MaterialWriter.writeFailedCallLogs}'s existing pattern for the generation flow).
     * Deliberately does not touch {@code features_extracted_at} (unlike
     * {@link #logFeatureExtractionCall}): a failed attempt must still be retryable on the
     * next request/reindex.
     */
    @Transactional
    public void logFailedCall(Repository repository, LlmUpstreamException failure) {
        BigDecimal estimatedCost = llmCostCalculator.estimate(
                failure.model(), failure.inputTokens(), failure.outputTokens());
        llmCallLogRepository.save(new LlmCallLog(
                repository, failure.model(), failure.inputTokens(), failure.outputTokens(),
                estimatedCost, failure.purpose()));
    }

    /**
     * Clears every {@code repo_feature} row for this repository — mirrors {@link
     * #clearRepositorySummary}'s "all files deleted" branch (design §②C): once the repo
     * summary itself is gone, any previously-extracted features would describe modules that
     * no longer exist. Also resets {@code features_extracted_at} to null (Week 6 critical-fix):
     * the repo summary this marker was tracking no longer exists either, so if this repository
     * later regains a summary (a subsequent reindex), extraction must be allowed to run again
     * rather than staying permanently skipped because of a marker from a summary that is gone.
     */
    @Transactional
    public void clearRepoFeatures(Repository repository) {
        repoFeatureRepository.deleteByRepositoryId(repository.getId());
        repository.setFeaturesExtractedAt(null);
        repositoryRepository.save(repository);
    }
}
