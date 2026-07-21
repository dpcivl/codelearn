package com.codelearn.service;

import com.codelearn.domain.ModuleSummary;
import com.codelearn.domain.RepoFeature;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.llm.FeatureExtractionClient;
import com.codelearn.llm.FeatureExtractionResult;
import com.codelearn.llm.LlmUpstreamException;
import com.codelearn.repository.ModuleSummaryRepository;
import com.codelearn.repository.RepoFeatureRepository;
import com.codelearn.repository.RepositoryRepository;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Backs {@code GET /repositories/{id}/sections} (design doc week6-feature-sections.md, the
 * "구현 승인 addendum" at the top of that file). Two independent write paths populate
 * {@code repo_feature}:
 * <ol>
 *   <li>{@link IndexingService}'s hierarchical-summary pass, whenever the repository summary
 *       is actually regenerated (the design's primary/1st path, unconditional going
 *       forward for every repo indexed after this slice ships);</li>
 *   <li>this class's {@link #getSections(Long)}, a <b>lazy, at-most-once-per-repository-
 *       summary-generation backfill</b> for repositories that were already READY <i>before</i>
 *       this slice shipped and therefore have no {@code repo_feature} rows yet, and won't get
 *       any until their next reindex. Without this, those repos would show no candidate chips
 *       until the user manually re-triggers indexing (design §④ "하위 호환" — this addendum
 *       closes that gap without a batch/backfill job).</li>
 * </ol>
 *
 * <p><b>Guarding the lazy path's real-token side effect (Week 6 critical-fix, review
 * week6-feature-sections.md §3):</b> the guard is "has an extraction been <i>attempted</i>
 * since the current repo summary was generated" (tracked by
 * {@code repository.features_extracted_at}, set in
 * {@link HierarchicalSummaryIndexWriter#logFeatureExtractionCall}), not merely "does
 * {@code repo_feature} have rows". Using row-presence alone would let a failed or
 * legitimately-empty extraction re-trigger a real Haiku call on every subsequent GET (the bug
 * this fix closes — a repeatedly-refreshed page, health-check bot, or transient Anthropic
 * outage would otherwise mean unbounded per-request cost). With the marker:
 * <ul>
 *   <li>a repository that already has {@code repo_feature} rows never re-extracts (first
 *       check, before acquiring any lock or even reading the marker — the overwhelmingly
 *       common case after a successful extraction skips everything else entirely);</li>
 *   <li>a repository whose marker is already set (extraction was attempted and completed —
 *       successfully or with zero features — since the current summary) never re-extracts
 *       either, even though {@code repo_feature} is empty;</li>
 *   <li>a repository whose extraction attempt <i>threw</i> (the call itself never produced a
 *       response — network failure, timeout, non-2xx) leaves the marker unset, so the next
 *       request is allowed to retry. This is a deliberate asymmetry: "a call went out and came
 *       back with nothing useful" (empty/unparseable JSON) is trusted as a real answer and not
 *       retried, but "the call never came back at all" is treated as not-yet-attempted so a
 *       transient outage doesn't permanently starve a repository of chips. See
 *       {@code HierarchicalSummaryIndexWriter#logFeatureExtractionCall} Javadoc for exactly
 *       where that line is drawn in code;</li>
 *   <li>two concurrent first-time requests for the <i>same</i> repository serialize on that
 *       repository's lock, and the second one re-reads both {@code repo_feature} rows and the
 *       repository's marker after acquiring it (so it observes the first request's write —
 *       including a marker-only write from an empty result — and skips its own extraction);</li>
 *   <li>requests for <i>different</i> repositories never block each other (a
 *       {@link ConcurrentHashMap}-per-id lock, not one global lock) — this endpoint's slow
 *       path (an LLM round-trip) must not serialize unrelated repositories' otherwise-fast
 *       reads.</li>
 * </ul>
 * This is JVM-local (single app instance, v0 scale, same assumption the rest of the
 * codebase already makes about deployment topology) — not a distributed lock.
 */
@Service
public class RepoFeatureService {

    private static final Logger log = LoggerFactory.getLogger(RepoFeatureService.class);

    private final RepositoryRepository repositoryRepository;
    private final RepoFeatureRepository repoFeatureRepository;
    private final ModuleSummaryRepository moduleSummaryRepository;
    private final FeatureExtractionClient featureExtractionClient;
    private final HierarchicalSummaryIndexWriter hierarchicalSummaryIndexWriter;

    /** Per-repository lock objects (design's "간단한 가드"), never removed -- unbounded
     * only in the number of distinct repositories ever backfilled, which is v0-scale. */
    private final ConcurrentHashMap<Long, Object> backfillLocks = new ConcurrentHashMap<>();

    public RepoFeatureService(RepositoryRepository repositoryRepository,
                               RepoFeatureRepository repoFeatureRepository,
                               ModuleSummaryRepository moduleSummaryRepository,
                               FeatureExtractionClient featureExtractionClient,
                               HierarchicalSummaryIndexWriter hierarchicalSummaryIndexWriter) {
        this.repositoryRepository = repositoryRepository;
        this.repoFeatureRepository = repoFeatureRepository;
        this.moduleSummaryRepository = moduleSummaryRepository;
        this.featureExtractionClient = featureExtractionClient;
        this.hierarchicalSummaryIndexWriter = hierarchicalSummaryIndexWriter;
    }

    /**
     * @throws RepositoryNotFoundException if no repository with this id exists — mapped to
     *                                      404 by {@code web.ApiExceptionHandler}, same as
     *                                      every other repository-scoped endpoint.
     */
    public List<RepoFeature> getSections(Long repositoryId) {
        Repository repository = repositoryRepository.findById(repositoryId)
                .orElseThrow(() -> new RepositoryNotFoundException(repositoryId));

        List<RepoFeature> existing = repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repositoryId);
        if (!existing.isEmpty()) {
            return existing;
        }
        if (!isBackfillEligible(repository)) {
            return List.of();
        }

        Object lock = backfillLocks.computeIfAbsent(repositoryId, id -> new Object());
        synchronized (lock) {
            // Re-check after acquiring the lock: another thread may have just finished the
            // exact backfill this thread was about to start -- either by writing rows, or
            // (Week 6 critical-fix) by only stamping the marker after an empty/failed-to-parse
            // result. Re-fetch the repository too: the in-memory `repository` this thread
            // loaded before the lock may be stale with respect to that marker write.
            List<RepoFeature> recheck = repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repositoryId);
            if (!recheck.isEmpty()) {
                return recheck;
            }
            Repository refreshed = repositoryRepository.findById(repositoryId)
                    .orElseThrow(() -> new RepositoryNotFoundException(repositoryId));
            if (refreshed.getFeaturesExtractedAt() != null) {
                return List.of();
            }
            return backfill(refreshed);
        }
    }

    /** READY, with a repo summary already generated, and no extraction attempted yet for that
     * summary (Week 6 critical-fix — {@code features_extracted_at == null}) is the only state
     * worth extracting from (design §④ "하위 호환" / §②C's own trigger condition, mirrored
     * here). */
    private static boolean isBackfillEligible(Repository repository) {
        return repository.getStatus() == RepositoryStatus.READY
                && repository.getRepoSummaryText() != null
                && repository.getFeaturesExtractedAt() == null;
    }

    private List<RepoFeature> backfill(Repository repository) {
        List<String> moduleSummaryTexts = moduleSummaryRepository.findByRepositoryId(repository.getId()).stream()
                .sorted(Comparator.comparing(ModuleSummary::getModulePath))
                .map(ModuleSummary::getSummaryText)
                .toList();
        try {
            // Slow external call — deliberately outside any @Transactional scope (R9, same
            // discipline as IndexingService's own LLM call sites).
            FeatureExtractionResult extraction = featureExtractionClient.extractFeatures(
                    repository.getIdentifier(), repository.getRepoSummaryText(), moduleSummaryTexts);
            hierarchicalSummaryIndexWriter.logFeatureExtractionCall(repository, extraction);
            if (extraction.features().isEmpty()) {
                return List.of();
            }
            hierarchicalSummaryIndexWriter.writeRepoFeatures(repository, extraction.features());
            return repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId());
        } catch (Exception backfillFailure) {
            // Week 6 (design doc indexing-failure-cost-accounting.md §②E): records the billed
            // usage of an already-successful-at-the-HTTP-level Haiku call this lazy backfill
            // still failed to use. Deliberately does NOT call logFeatureExtractionCall (that
            // stamps features_extracted_at, permanently blocking retry) -- logFailedCall only
            // logs the llm_call_log row, leaving the marker null so the next GET can retry
            // (isBackfillEligible's contract, unchanged).
            if (backfillFailure instanceof LlmUpstreamException llmFailure && llmFailure.hasUsage()) {
                hierarchicalSummaryIndexWriter.logFailedCall(repository, llmFailure);
            }
            log.warn("Skipping lazy feature backfill for '{}' after failure",
                    repository.getIdentifier(), backfillFailure);
            return List.of();
        }
    }
}
