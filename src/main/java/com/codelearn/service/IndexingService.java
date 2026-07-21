package com.codelearn.service;

import com.codelearn.domain.CodeChunk;
import com.codelearn.domain.FileSummary;
import com.codelearn.domain.ModuleSummary;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.domain.SourceFile;
import com.codelearn.indexing.ChunkResult;
import com.codelearn.indexing.Chunker;
import com.codelearn.indexing.FileCollector;
import com.codelearn.indexing.LanguageDetector;
import com.codelearn.indexing.RepositorySource;
import com.codelearn.llm.EmbeddingBatchResult;
import com.codelearn.llm.FeatureExtractionClient;
import com.codelearn.llm.FeatureExtractionResult;
import com.codelearn.llm.HierarchicalSummaryClient;
import com.codelearn.llm.LlmUpstreamException;
import com.codelearn.llm.SummarizationClient;
import com.codelearn.llm.SummaryResult;
import com.codelearn.llm.VoyageEmbeddingClient;
import com.codelearn.repository.CodeChunkRepository;
import com.codelearn.repository.FileSummaryRepository;
import com.codelearn.repository.ModuleSummaryRepository;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.repository.SourceFileRepository;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Orchestrates the indexing pipeline: resolve source -> collect candidate files -> per
 * file, hash-skip unchanged files or chunk + summarize (Haiku) changed/new ones ->
 * persist -> remove files deleted from disk (Week 2, design doc week2-indexing.md §3) ->
 * embedding backfill pass -> hierarchical (module/repo) summary pass (Week 3, design doc
 * week3-embeddings-rag.md §4) -> flip repository status. Runs synchronously (the @Async
 * wrapper is a Week 4 concern, not built here).
 *
 * Per design R9 (both weeks), network calls (Haiku/Voyage) happen here, OUTSIDE any DB
 * transaction; only the *IndexWriter beans' short transactional methods touch the DB.
 */
@Service
public class IndexingService {

    private static final Logger log = LoggerFactory.getLogger(IndexingService.class);

    /** Input truncation cap for the Haiku summary call (design §2.d — cost defense). */
    static final int SUMMARY_INPUT_CHAR_LIMIT = 6000;

    private final RepositoryRepository repositoryRepository;
    private final SourceFileRepository sourceFileRepository;
    private final FileSummaryRepository fileSummaryRepository;
    private final CodeChunkRepository codeChunkRepository;
    private final ModuleSummaryRepository moduleSummaryRepository;
    private final FileIndexWriter fileIndexWriter;
    private final EmbeddingIndexWriter embeddingIndexWriter;
    private final HierarchicalSummaryIndexWriter hierarchicalSummaryIndexWriter;
    private final SummarizationClient summarizationClient;
    private final VoyageEmbeddingClient voyageEmbeddingClient;
    private final HierarchicalSummaryClient hierarchicalSummaryClient;
    private final FeatureExtractionClient featureExtractionClient;
    private final FileCollector fileCollector;
    private final Chunker chunker;

    public IndexingService(RepositoryRepository repositoryRepository,
                            SourceFileRepository sourceFileRepository,
                            FileSummaryRepository fileSummaryRepository,
                            CodeChunkRepository codeChunkRepository,
                            ModuleSummaryRepository moduleSummaryRepository,
                            FileIndexWriter fileIndexWriter,
                            EmbeddingIndexWriter embeddingIndexWriter,
                            HierarchicalSummaryIndexWriter hierarchicalSummaryIndexWriter,
                            SummarizationClient summarizationClient,
                            VoyageEmbeddingClient voyageEmbeddingClient,
                            HierarchicalSummaryClient hierarchicalSummaryClient,
                            FeatureExtractionClient featureExtractionClient) {
        this.repositoryRepository = repositoryRepository;
        this.sourceFileRepository = sourceFileRepository;
        this.fileSummaryRepository = fileSummaryRepository;
        this.codeChunkRepository = codeChunkRepository;
        this.moduleSummaryRepository = moduleSummaryRepository;
        this.fileIndexWriter = fileIndexWriter;
        this.embeddingIndexWriter = embeddingIndexWriter;
        this.hierarchicalSummaryIndexWriter = hierarchicalSummaryIndexWriter;
        this.summarizationClient = summarizationClient;
        this.voyageEmbeddingClient = voyageEmbeddingClient;
        this.hierarchicalSummaryClient = hierarchicalSummaryClient;
        this.featureExtractionClient = featureExtractionClient;
        this.fileCollector = new FileCollector();
        this.chunker = new Chunker();
    }

    public IndexingResult indexRepository(String identifier, RepositorySource source) {
        Repository repository = repositoryRepository.findByIdentifier(identifier)
                .orElseGet(() -> repositoryRepository.save(new Repository(identifier, RepositoryStatus.PENDING)));
        repository.setStatus(RepositoryStatus.INDEXING);
        // Week 6 (design doc week6-indexing-status.md §②A): redundant with
        // IndexingReservationWriter.reserve()'s own clear for the normal REST-triggered
        // path, but this method is also called directly by tests/non-REST callers that
        // skip that writer -- clearing here too keeps a stale FAILED reason from
        // surviving into a run that goes on to succeed.
        repository.setErrorMessage(null);
        repository = repositoryRepository.save(repository);

        int processed = 0;
        int skipped = 0;
        int failed = 0;
        int deleted = 0;
        try {
            Set<String> changedModules = new HashSet<>();
            Path directory = source.resolveLocalDirectory();
            try {
                List<Path> candidates = fileCollector.collect(directory);
                Set<String> scannedPaths = new HashSet<>();
                for (Path relativePath : candidates) {
                    String path = normalize(relativePath);
                    scannedPaths.add(path);
                    try {
                        if (processFile(repository, directory, relativePath, path)) {
                            processed++;
                            changedModules.add(modulePathOf(path));
                        } else {
                            skipped++;
                        }
                    } catch (Exception fileFailure) {
                        failed++;
                        // Week 6 (design doc indexing-failure-cost-accounting.md §②E): records
                        // the billed usage of an already-successful-at-the-HTTP-level Haiku call
                        // that this file's processing still failed on (blank summary or a
                        // content-parsing failure inside HaikuSummaryClient itself) -- purely a
                        // logging side effect, isolation/rethrow behavior below is unchanged.
                        if (fileFailure instanceof LlmUpstreamException llmFailure && llmFailure.hasUsage()) {
                            fileIndexWriter.writeFailedFileSummary(repository, llmFailure);
                        }
                        log.warn("Skipping file '{}' in repository '{}' after processing failure",
                                path, identifier, fileFailure);
                    }
                }
                List<String> deletedPaths = fileIndexWriter.deleteStaleFiles(repository, scannedPaths);
                deleted = deletedPaths.size();
                // A file being deleted (rather than reprocessed) still changes its module's
                // membership -- it must not be treated as "unchanged" by the hierarchical
                // summary pass below (design §2.e's incremental rule is about cost defense on
                // truly-unchanged reindexes, not about ignoring deletions).
                deletedPaths.forEach(deletedPath -> changedModules.add(modulePathOf(deletedPath)));
            } finally {
                source.cleanup();
            }

            runEmbeddingBackfill(repository);
            runHierarchicalSummaryPass(repository, changedModules);

            repository.setStatus(RepositoryStatus.READY);
            repository.setLastIndexedAt(OffsetDateTime.now());
            repositoryRepository.save(repository);
        } catch (Exception pipelineFailure) {
            repository.setStatus(RepositoryStatus.FAILED);
            // Week 6 (design doc week6-indexing-status.md §②A): a fixed, pre-sanitized
            // reason for the API/DB -- the original exception (which may contain server
            // temp-directory paths, see IndexingFailureMessages' Javadoc) is deliberately
            // NOT stored here, only logged below in full.
            repository.setErrorMessage(IndexingFailureMessages.forFailure(pipelineFailure));
            repositoryRepository.save(repository);
            // Original exception is logged in full by the caller (AsyncIndexingRunner /
            // any test driving this synchronously) -- not duplicated here; only the
            // sanitized errorMessage above goes to the DB/API (design §②A's "정제된 사유는
            // DB/API, 원본 스택은 서버 로그" split).
            throw new IndexingException("Indexing failed for repository '" + identifier + "'", pipelineFailure);
        }

        log.info("Indexed repository '{}': processed={} skipped={} failed={} deleted={}",
                identifier, processed, skipped, failed, deleted);
        return new IndexingResult(processed, skipped, failed, deleted);
    }

    /** @return true if the file was (re)processed, false if it was skipped (unchanged hash). */
    private boolean processFile(Repository repository, Path rootDir, Path relativePath, String path)
            throws IOException {
        byte[] bytes = Files.readAllBytes(rootDir.resolve(relativePath));
        String contentHash = sha256Hex(bytes);

        Optional<SourceFile> existing =
                sourceFileRepository.findByRepositoryIdAndPath(repository.getId(), path);
        if (existing.isPresent() && existing.get().getContentHash().equals(contentHash)) {
            return false;
        }

        String language = LanguageDetector.detect(relativePath);
        String content = new String(bytes, StandardCharsets.UTF_8);
        List<ChunkResult> chunks = chunker.chunk(content, language);
        String truncatedContent = content.length() > SUMMARY_INPUT_CHAR_LIMIT
                ? content.substring(0, SUMMARY_INPUT_CHAR_LIMIT)
                : content;

        // Slow external call — deliberately outside any @Transactional scope (R9).
        SummaryResult summary = summarizationClient.summarizeFile(path, language, truncatedContent);
        if (summary.summaryText() == null || summary.summaryText().isBlank()) {
            // Treated the same as any other per-file failure (caught by the caller's
            // try/catch): a blank summary must never be persisted, since W3's RAG search
            // would otherwise index an empty file_summary row as if it were real content.
            // LlmUpstreamException (not a bare IllegalStateException) so the caller's catch
            // can still record the billed usage this already-successful Haiku call consumed
            // (design doc indexing-failure-cost-accounting.md §②D) -- SummaryResult always
            // carries model/inputTokens/outputTokens by this point, since the client only
            // returns here after passing its own two content-validity checks.
            throw new LlmUpstreamException(
                    "Summarization returned a blank summary for file: " + path,
                    "FILE_SUMMARY_FAILED", summary.model(), summary.inputTokens(), summary.outputTokens());
        }

        fileIndexWriter.writeFileResult(repository, path, contentHash, language, chunks, summary);
        return true;
    }

    /**
     * Week 3 pass (i): fills the embedding of every code_chunk in this repository whose
     * embedding is still null, one Voyage call per source file (design §2.d/§4-i). Fully
     * unchanged reindexes find nothing to embed (zero Voyage calls) — this is the core
     * cost defense (design R2). Each file's embedding failure is isolated (caught, logged,
     * skipped) the same way a Week 2 per-file summarization failure is; it never fails the
     * whole repository.
     */
    private void runEmbeddingBackfill(Repository repository) {
        List<CodeChunk> pending =
                codeChunkRepository.findBySourceFileRepositoryIdAndEmbeddingIsNull(repository.getId());
        if (pending.isEmpty()) {
            return;
        }
        Map<Long, List<CodeChunk>> chunksBySourceFileId = pending.stream()
                .collect(Collectors.groupingBy(c -> c.getSourceFile().getId(), LinkedHashMap::new, Collectors.toList()));

        for (List<CodeChunk> chunks : chunksBySourceFileId.values()) {
            SourceFile sourceFile = chunks.get(0).getSourceFile();
            try {
                List<String> texts = chunks.stream().map(CodeChunk::getContent).toList();
                // Slow external call — deliberately outside any @Transactional scope (R9).
                EmbeddingBatchResult result = voyageEmbeddingClient.embed(texts);
                if (result.embeddings().size() != chunks.size()) {
                    throw new IllegalStateException("Voyage returned " + result.embeddings().size()
                            + " embeddings for " + chunks.size() + " chunks in file: " + sourceFile.getPath());
                }
                for (float[] vector : result.embeddings()) {
                    if (vector.length != CodeChunk.EMBEDDING_DIM) {
                        // Fail-fast rather than silently persist a wrong-shaped vector (R3).
                        throw new IllegalStateException("Voyage embedding dimension mismatch for file '"
                                + sourceFile.getPath() + "': expected " + CodeChunk.EMBEDDING_DIM
                                + " but got " + vector.length);
                    }
                }
                embeddingIndexWriter.writeEmbeddings(
                        repository, chunks, result.embeddings(), result.model(), result.inputTokens());
            } catch (Exception embeddingFailure) {
                log.warn("Skipping embedding backfill for file '{}' in repository '{}' after failure",
                        sourceFile.getPath(), repository.getIdentifier(), embeddingFailure);
            }
        }
    }

    /**
     * Week 3 pass (ii): regenerates module and repository summaries, but only where
     * needed (design §2.e's incremental rule, the core defense against R7 "cost re-blowup
     * at the upper layers"):
     * <ul>
     *   <li>a module is regenerated only if it is in {@code changedModules} or has no
     *       existing {@code module_summary} row yet (first index)</li>
     *   <li>the repository summary is regenerated only if any module changed, or it has
     *       no existing repo summary yet (first index)</li>
     * </ul>
     * A fully-unchanged reindex (empty {@code changedModules}, every module/repo summary
     * already present) makes zero Haiku calls here.
     */
    private void runHierarchicalSummaryPass(Repository repository, Set<String> changedModules) {
        List<SourceFile> allFiles = sourceFileRepository.findByRepositoryId(repository.getId());
        Map<String, List<SourceFile>> filesByModule = allFiles.stream()
                .collect(Collectors.groupingBy(sf -> modulePathOf(sf.getPath()), LinkedHashMap::new, Collectors.toList()));

        Map<Long, String> summaryTextBySourceFileId = fileSummaryRepository
                .findBySourceFileIdIn(allFiles.stream().map(SourceFile::getId).toList())
                .stream()
                .collect(Collectors.toMap(fs -> fs.getSourceFile().getId(), FileSummary::getSummaryText));

        Set<String> existingModuleSummaryPaths = moduleSummaryRepository.findByRepositoryId(repository.getId())
                .stream().map(ModuleSummary::getModulePath).collect(Collectors.toSet());

        for (Map.Entry<String, List<SourceFile>> entry : filesByModule.entrySet()) {
            String modulePath = entry.getKey();
            boolean needsRegeneration =
                    changedModules.contains(modulePath) || !existingModuleSummaryPaths.contains(modulePath);
            if (!needsRegeneration) {
                continue;
            }
            try {
                List<String> childSummaries = entry.getValue().stream()
                        .sorted(Comparator.comparing(SourceFile::getPath))
                        .map(sf -> summaryTextBySourceFileId.get(sf.getId()))
                        .filter(Objects::nonNull)
                        .toList();
                if (childSummaries.isEmpty()) {
                    continue;
                }
                // Slow external call — deliberately outside any @Transactional scope (R9).
                SummaryResult result = hierarchicalSummaryClient.summarizeModule(modulePath, childSummaries);
                if (result.summaryText() == null || result.summaryText().isBlank()) {
                    // Mirrors processFile's blank-summary guard above (backlog "모듈/레포 요약
                    // 공백 미검증" item, discovered in indexing-failure-cost-accounting.md
                    // §③-4): a blank module summary must never be persisted over an existing
                    // one, since W3's RAG search and the repo-summary pass below both treat any
                    // stored module_summary row as real content.
                    throw new LlmUpstreamException(
                            "Module summarization returned a blank summary for module: " + modulePath,
                            "MODULE_SUMMARY_FAILED", result.model(), result.inputTokens(), result.outputTokens());
                }
                hierarchicalSummaryIndexWriter.writeModuleSummary(repository, modulePath, result);
            } catch (Exception moduleFailure) {
                // Week 6 (design doc indexing-failure-cost-accounting.md §②E) -- see the
                // equivalent comment on the per-file catch above for the full rationale.
                if (moduleFailure instanceof LlmUpstreamException llmFailure && llmFailure.hasUsage()) {
                    hierarchicalSummaryIndexWriter.logFailedCall(repository, llmFailure);
                }
                log.warn("Skipping module summary for '{}' in repository '{}' after failure",
                        modulePath, repository.getIdentifier(), moduleFailure);
            }
        }

        hierarchicalSummaryIndexWriter.deleteOrphanedModuleSummaries(repository, filesByModule.keySet());

        boolean regenerateRepoSummary = !changedModules.isEmpty() || repository.getRepoSummaryText() == null;
        if (!regenerateRepoSummary) {
            return;
        }
        List<ModuleSummary> moduleSummaries = moduleSummaryRepository.findByRepositoryId(repository.getId());
        if (moduleSummaries.isEmpty()) {
            // No modules remain to summarize (e.g. every file in the repository was just
            // deleted, so deleteOrphanedModuleSummaries() above removed the last
            // module_summary rows). Leaving repository.repo_summary_* untouched here would
            // keep describing modules that no longer exist; clear it instead. The repo
            // still indexed successfully, so it stays READY -- just with no summary.
            if (repository.getRepoSummaryText() != null) {
                // Week 6: any previously-extracted features would now describe modules
                // that no longer exist -- clear them alongside the summary they were
                // derived from (design doc week6-feature-sections.md §②C).
                hierarchicalSummaryIndexWriter.clearRepositorySummary(repository);
                hierarchicalSummaryIndexWriter.clearRepoFeatures(repository);
            }
            return;
        }
        try {
            List<String> texts = moduleSummaries.stream()
                    .sorted(Comparator.comparing(ModuleSummary::getModulePath))
                    .map(ModuleSummary::getSummaryText)
                    .toList();
            // Slow external call — deliberately outside any @Transactional scope (R9).
            SummaryResult result =
                    hierarchicalSummaryClient.summarizeRepository(repository.getIdentifier(), texts);
            if (result.summaryText() == null || result.summaryText().isBlank()) {
                // Mirrors processFile's blank-summary guard (backlog "모듈/레포 요약 공백 미검증"
                // item): a blank repo summary must never be persisted, and must never reach
                // extractAndWriteFeatures below (feature extraction on an empty summary would
                // be a wasted Haiku call over nothing).
                throw new LlmUpstreamException(
                        "Repository summarization returned a blank summary for repository: "
                                + repository.getIdentifier(),
                        "REPO_SUMMARY_FAILED", result.model(), result.inputTokens(), result.outputTokens());
            }
            hierarchicalSummaryIndexWriter.writeRepositorySummary(repository, result);
            // Week 6: only reached once the repository summary write above has actually
            // succeeded (design §②C) -- the feature extraction input is that same fresh
            // summary text plus the module summaries this pass just used, no extra query.
            extractAndWriteFeatures(repository, result, texts);
        } catch (Exception repoSummaryFailure) {
            // Week 6 (design doc indexing-failure-cost-accounting.md §②E) -- see the
            // equivalent comment on the per-file catch above for the full rationale.
            if (repoSummaryFailure instanceof LlmUpstreamException llmFailure && llmFailure.hasUsage()) {
                hierarchicalSummaryIndexWriter.logFailedCall(repository, llmFailure);
            }
            log.warn("Skipping repository summary for '{}' after failure",
                    repository.getIdentifier(), repoSummaryFailure);
        }
    }

    /**
     * Week 6 pass (iii): extracts and persists "feature/topic" candidates from the
     * repository summary that was just (re)written, plus the module summaries this pass
     * used (design doc week6-feature-sections.md §②C/§②E). Isolated in its own try/catch,
     * same pattern as every other per-step failure in this method (design §②E's stated
     * intent: this step failing must never roll back the repository summary that was just
     * successfully written, nor fail the indexing run).
     */
    private void extractAndWriteFeatures(Repository repository, SummaryResult repoSummaryResult,
                                          List<String> moduleSummaryTexts) {
        try {
            // Slow external call — deliberately outside any @Transactional scope (R9).
            FeatureExtractionResult extraction = featureExtractionClient.extractFeatures(
                    repository.getIdentifier(), repoSummaryResult.summaryText(), moduleSummaryTexts);
            // Always logged, even if parsing below yields zero features (design §②E: cost
            // narrative completeness must not depend on parse success).
            hierarchicalSummaryIndexWriter.logFeatureExtractionCall(repository, extraction);
            if (!extraction.features().isEmpty()) {
                hierarchicalSummaryIndexWriter.writeRepoFeatures(repository, extraction.features());
            }
        } catch (Exception featureExtractionFailure) {
            // Week 6 (design doc indexing-failure-cost-accounting.md §②E) -- see the
            // equivalent comment on the per-file catch above for the full rationale.
            if (featureExtractionFailure instanceof LlmUpstreamException llmFailure && llmFailure.hasUsage()) {
                hierarchicalSummaryIndexWriter.logFailedCall(repository, llmFailure);
            }
            log.warn("Skipping feature extraction for '{}' after failure",
                    repository.getIdentifier(), featureExtractionFailure);
        }
    }

    /** Module boundary = a file's immediate parent directory (design §2.e); "" for root files. */
    private static String modulePathOf(String filePath) {
        int lastSlash = filePath.lastIndexOf('/');
        return lastSlash < 0 ? "" : filePath.substring(0, lastSlash);
    }

    private static String normalize(Path relativePath) {
        return relativePath.toString().replace('\\', '/');
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
