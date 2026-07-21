package com.codelearn.service;

import com.codelearn.domain.CodeChunk;
import com.codelearn.domain.FileSummary;
import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.Repository;
import com.codelearn.domain.SourceFile;
import com.codelearn.indexing.ChunkResult;
import com.codelearn.llm.LlmCostCalculator;
import com.codelearn.llm.LlmUpstreamException;
import com.codelearn.llm.SummaryResult;
import com.codelearn.repository.CodeChunkRepository;
import com.codelearn.repository.FileSummaryRepository;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.SourceFileRepository;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * DB-only writes for the indexing pipeline, kept in a separate bean (not inlined into
 * IndexingService) so its @Transactional methods actually go through the Spring proxy
 * instead of being skipped by self-invocation. Per design R9, these methods must never
 * contain a network call — chunking and the Haiku summarization call always happen in
 * IndexingService *before* calling here, so a DB connection is never held open across
 * a slow external call.
 */
@Service
public class FileIndexWriter {

    private final SourceFileRepository sourceFileRepository;
    private final FileSummaryRepository fileSummaryRepository;
    private final CodeChunkRepository codeChunkRepository;
    private final LlmCallLogRepository llmCallLogRepository;
    private final LlmCostCalculator llmCostCalculator;

    public FileIndexWriter(SourceFileRepository sourceFileRepository,
                            FileSummaryRepository fileSummaryRepository,
                            CodeChunkRepository codeChunkRepository,
                            LlmCallLogRepository llmCallLogRepository,
                            LlmCostCalculator llmCostCalculator) {
        this.sourceFileRepository = sourceFileRepository;
        this.fileSummaryRepository = fileSummaryRepository;
        this.codeChunkRepository = codeChunkRepository;
        this.llmCallLogRepository = llmCallLogRepository;
        this.llmCostCalculator = llmCostCalculator;
    }

    /**
     * Persists the result of processing one new/changed file: upserts the SourceFile
     * row, replaces its chunks + summary, and logs the LLM call (token counts plus a
     * best-effort estimated_cost from {@link LlmCostCalculator}, null for an unpriced
     * model — Week 4c). One short transaction per file (R4/R7).
     */
    @Transactional
    public void writeFileResult(Repository repository, String path, String contentHash, String language,
                                 List<ChunkResult> chunks, SummaryResult summary) {
        SourceFile sourceFile = sourceFileRepository.findByRepositoryIdAndPath(repository.getId(), path)
                .orElse(null);
        if (sourceFile == null) {
            sourceFile = new SourceFile(repository, path, contentHash, language);
            sourceFile = sourceFileRepository.save(sourceFile);
        } else {
            sourceFile.setContentHash(contentHash);
            sourceFile.setLanguage(language);
            sourceFileRepository.save(sourceFile);
            // Changed file: drop the stale chunks/summary before writing the new ones.
            codeChunkRepository.deleteBySourceFileId(sourceFile.getId());
            fileSummaryRepository.deleteBySourceFileId(sourceFile.getId());
        }

        for (ChunkResult chunk : chunks) {
            codeChunkRepository.save(new CodeChunk(
                    sourceFile, chunk.content(), chunk.symbolName(), chunk.startLine(), chunk.endLine()));
        }

        fileSummaryRepository.save(new FileSummary(
                sourceFile, summary.summaryText(), summary.outputTokens(), summary.model()));

        BigDecimal estimatedCost = llmCostCalculator.estimate(
                summary.model(), summary.inputTokens(), summary.outputTokens());
        llmCallLogRepository.save(new LlmCallLog(
                repository, summary.model(), summary.inputTokens(), summary.outputTokens(),
                estimatedCost, "FILE_SUMMARY"));
    }

    /**
     * Logs a failed Haiku file-summarization call ({@code FILE_SUMMARY_FAILED}, design doc
     * indexing-failure-cost-accounting.md §②E) — no SourceFile/FileSummary/CodeChunk write,
     * only the {@code llm_call_log} row for the billed usage that call already consumed. The
     * purpose string is read straight off {@code failure} rather than hardcoded here, since
     * both of {@link com.codelearn.llm.HaikuSummaryClient}'s own throw sites and
     * {@code IndexingService.processFile}'s blank-summary check all use this same purpose
     * (§②D) and this method has no way to distinguish which one threw, nor any need to.
     */
    @Transactional
    public void writeFailedFileSummary(Repository repository, LlmUpstreamException failure) {
        BigDecimal estimatedCost = llmCostCalculator.estimate(
                failure.model(), failure.inputTokens(), failure.outputTokens());
        llmCallLogRepository.save(new LlmCallLog(
                repository, failure.model(), failure.inputTokens(), failure.outputTokens(),
                estimatedCost, failure.purpose()));
    }

    /**
     * Deletes SourceFile rows for this repository whose path was not seen in the
     * current scan (i.e. the file no longer exists on disk). DB-level ON DELETE CASCADE
     * removes the associated file_summary/code_chunk rows.
     *
     * @return the paths of the deleted files. Week 3's hierarchical summary pass folds
     *         each deleted path's module into {@code changedModules} too (IndexingService)
     *         — a module that lost a file is not "unchanged" even though no file was
     *         reprocessed, so its summary must not be silently left stale.
     */
    @Transactional
    public List<String> deleteStaleFiles(Repository repository, Set<String> scannedPaths) {
        List<SourceFile> existing = sourceFileRepository.findByRepositoryId(repository.getId());
        List<String> deletedPaths = new ArrayList<>();
        for (SourceFile sourceFile : existing) {
            if (!scannedPaths.contains(sourceFile.getPath())) {
                sourceFileRepository.delete(sourceFile);
                deletedPaths.add(sourceFile.getPath());
            }
        }
        return deletedPaths;
    }
}
