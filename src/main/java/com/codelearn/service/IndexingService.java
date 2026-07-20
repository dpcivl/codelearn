package com.codelearn.service;

import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.indexing.ChunkResult;
import com.codelearn.indexing.Chunker;
import com.codelearn.indexing.FileCollector;
import com.codelearn.indexing.LanguageDetector;
import com.codelearn.indexing.RepositorySource;
import com.codelearn.llm.SummarizationClient;
import com.codelearn.llm.SummaryResult;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.repository.SourceFileRepository;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Orchestrates the Week 2 indexing pipeline (design doc §3): resolve source -> collect
 * candidate files -> per file, hash-skip unchanged files or chunk + summarize (Haiku)
 * changed/new ones -> persist -> remove files deleted from disk -> flip repository
 * status. Runs synchronously (the @Async wrapper is a Week 4 concern, not built here).
 *
 * Per design R9, network calls (chunking is CPU-only but the Haiku summarization call
 * is a slow external call) happen here, OUTSIDE any DB transaction; only
 * FileIndexWriter's short per-file methods touch the DB inside a transaction.
 */
@Service
public class IndexingService {

    private static final Logger log = LoggerFactory.getLogger(IndexingService.class);

    /** Input truncation cap for the Haiku summary call (design §2.d — cost defense). */
    static final int SUMMARY_INPUT_CHAR_LIMIT = 6000;

    private final RepositoryRepository repositoryRepository;
    private final SourceFileRepository sourceFileRepository;
    private final FileIndexWriter fileIndexWriter;
    private final SummarizationClient summarizationClient;
    private final FileCollector fileCollector;
    private final Chunker chunker;

    public IndexingService(RepositoryRepository repositoryRepository,
                            SourceFileRepository sourceFileRepository,
                            FileIndexWriter fileIndexWriter,
                            SummarizationClient summarizationClient) {
        this.repositoryRepository = repositoryRepository;
        this.sourceFileRepository = sourceFileRepository;
        this.fileIndexWriter = fileIndexWriter;
        this.summarizationClient = summarizationClient;
        this.fileCollector = new FileCollector();
        this.chunker = new Chunker();
    }

    public IndexingResult indexRepository(String identifier, RepositorySource source) {
        Repository repository = repositoryRepository.findByIdentifier(identifier)
                .orElseGet(() -> repositoryRepository.save(new Repository(identifier, RepositoryStatus.PENDING)));
        repository.setStatus(RepositoryStatus.INDEXING);
        repository = repositoryRepository.save(repository);

        int processed = 0;
        int skipped = 0;
        int failed = 0;
        int deleted = 0;
        try {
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
                        } else {
                            skipped++;
                        }
                    } catch (Exception fileFailure) {
                        failed++;
                        log.warn("Skipping file '{}' in repository '{}' after processing failure",
                                path, identifier, fileFailure);
                    }
                }
                deleted = fileIndexWriter.deleteStaleFiles(repository, scannedPaths);
            } finally {
                source.cleanup();
            }

            repository.setStatus(RepositoryStatus.READY);
            repository.setLastIndexedAt(OffsetDateTime.now());
            repositoryRepository.save(repository);
        } catch (Exception pipelineFailure) {
            repository.setStatus(RepositoryStatus.FAILED);
            repositoryRepository.save(repository);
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

        Optional<com.codelearn.domain.SourceFile> existing =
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
            throw new IllegalStateException("Summarization returned a blank summary for file: " + path);
        }

        fileIndexWriter.writeFileResult(repository, path, contentHash, language, chunks, summary);
        return true;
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
