package com.codelearn.service;

import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.repository.CodeChunkRepository;
import com.codelearn.repository.FileSummaryRepository;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.repository.SourceFileRepository;
import com.codelearn.web.dto.IndexingProgressResponse;
import java.time.OffsetDateTime;
import org.springframework.stereotype.Service;

/**
 * Builds {@link IndexingProgressResponse} for {@code GET /repositories/{id}/progress}
 * (design doc week6-indexing-status.md §②B). Purely a read/aggregate layer over four
 * existing tables — no LLM calls, no writes, and (per the design's explicit rejection of
 * §③.6) no changes to the indexing pipeline itself: this is a best-effort heuristic
 * derived entirely from counters the pipeline already leaves behind.
 *
 * <p><b>Fixed query count per request: 6</b> — one {@link RepositoryRepository#findById}
 * (doubles as the 404 existence check and the source of {@code status}), plus the five
 * count/max aggregates below. All five are covered by existing indexes (see each
 * repository method's own Javadoc) — no new index needed at v0 scale.
 *
 * <p><b>No percent/denominator field</b> (design §②B "미확정 total 문제"): the total
 * number of candidate files in a repository is never persisted (only known transiently
 * inside {@code FileCollector.collect()} during an active run), so a "N / total" ratio
 * would imply a denominator that does not actually exist yet. Callers get raw counts +
 * a coarse {@code phase} label instead.
 */
@Service
public class IndexingProgressService {

    private final RepositoryRepository repositoryRepository;
    private final SourceFileRepository sourceFileRepository;
    private final FileSummaryRepository fileSummaryRepository;
    private final CodeChunkRepository codeChunkRepository;
    private final LlmCallLogRepository llmCallLogRepository;

    public IndexingProgressService(RepositoryRepository repositoryRepository,
                                    SourceFileRepository sourceFileRepository,
                                    FileSummaryRepository fileSummaryRepository,
                                    CodeChunkRepository codeChunkRepository,
                                    LlmCallLogRepository llmCallLogRepository) {
        this.repositoryRepository = repositoryRepository;
        this.sourceFileRepository = sourceFileRepository;
        this.fileSummaryRepository = fileSummaryRepository;
        this.codeChunkRepository = codeChunkRepository;
        this.llmCallLogRepository = llmCallLogRepository;
    }

    /**
     * @throws RepositoryNotFoundException if no repository with this id exists — mapped
     *                                      to 404 by {@code web.ApiExceptionHandler}, the
     *                                      same exception {@code RepositoryController}
     *                                      already uses for {@code GET /repositories/{id}}.
     */
    public IndexingProgressResponse buildProgress(Long repositoryId) {
        Repository repository = repositoryRepository.findById(repositoryId)
                .orElseThrow(() -> new RepositoryNotFoundException(repositoryId));

        long filesCollected = sourceFileRepository.countByRepositoryId(repositoryId);
        long filesSummarized = fileSummaryRepository.countByRepositoryId(repositoryId);
        long chunksTotal = codeChunkRepository.countByRepositoryId(repositoryId);
        long chunksEmbedded = codeChunkRepository.countEmbeddedByRepositoryId(repositoryId);
        OffsetDateTime lastActivityAt = llmCallLogRepository.findMaxCreatedAtByRepositoryId(repositoryId)
                .orElse(null);

        String phase = repository.getStatus() == RepositoryStatus.INDEXING
                ? phaseFor(filesCollected, chunksTotal, chunksEmbedded)
                : null;

        return new IndexingProgressResponse(repositoryId, repository.getStatus().name(), phase,
                filesCollected, filesSummarized, chunksTotal, chunksEmbedded, lastActivityAt,
                repository.getIndexingStartedAt());
    }

    /**
     * Heuristic-only phase inference (design §②B) — not a real state machine, just "roughly
     * where in the pipeline this run is" derived from counters that only ever grow during
     * one indexing run:
     * <ul>
     *   <li>{@code filesCollected == 0}: nothing written yet -> COLLECTING</li>
     *   <li>{@code chunksEmbedded == 0}: still inside the per-file loop (chunking +
     *       Haiku summarization) -> SUMMARIZING</li>
     *   <li>{@code 0 < chunksEmbedded < chunksTotal}: embedding backfill pass -> EMBEDDING</li>
     *   <li>otherwise ({@code chunksTotal > 0 && chunksEmbedded >= chunksTotal}): the
     *       per-file work is done -> FINALIZING (hierarchical summary pass, which does not
     *       move any of these four counters)</li>
     * </ul>
     */
    private static String phaseFor(long filesCollected, long chunksTotal, long chunksEmbedded) {
        if (filesCollected == 0) {
            return "COLLECTING";
        }
        if (chunksEmbedded == 0) {
            return "SUMMARIZING";
        }
        if (chunksEmbedded < chunksTotal) {
            return "EMBEDDING";
        }
        return "FINALIZING";
    }
}
