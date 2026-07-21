package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.CodeChunk;
import com.codelearn.domain.FileSummary;
import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.ModuleSummary;
import com.codelearn.domain.RepoFeature;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.domain.SourceFile;
import com.codelearn.indexing.GitCloneSource;
import com.codelearn.indexing.LocalPathSource;
import com.codelearn.indexing.RepositorySource;
import com.codelearn.llm.EmbeddingBatchResult;
import com.codelearn.llm.ExtractedFeature;
import com.codelearn.llm.FeatureExtractionClient;
import com.codelearn.llm.FeatureExtractionResult;
import com.codelearn.llm.HierarchicalSummaryClient;
import com.codelearn.llm.LlmCostCalculator;
import com.codelearn.llm.SummarizationClient;
import com.codelearn.llm.SummaryResult;
import com.codelearn.llm.VoyageEmbeddingClient;
import com.codelearn.repository.CodeChunkRepository;
import com.codelearn.repository.FileSummaryRepository;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.ModuleSummaryRepository;
import com.codelearn.repository.RepoFeatureRepository;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.repository.SourceFileRepository;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;

/**
 * End-to-end pipeline test against a real Postgres (Testcontainers). The LLM call is
 * mocked via @MockBean so this test makes zero real network calls and spends zero
 * tokens — that mock entirely replaces HaikuSummaryClient in the Spring context.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class IndexingServiceTest {

    private static final int SAMPLE_REPO_FILE_COUNT = 5; // Calculator.java, utils.py, app.js, README.md, config.txt

    @Autowired
    private IndexingService indexingService;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private SourceFileRepository sourceFileRepository;

    @Autowired
    private FileSummaryRepository fileSummaryRepository;

    @Autowired
    private CodeChunkRepository codeChunkRepository;

    @Autowired
    private LlmCallLogRepository llmCallLogRepository;

    @Autowired
    private ModuleSummaryRepository moduleSummaryRepository;

    @Autowired
    private RepoFeatureRepository repoFeatureRepository;

    @Autowired
    private LlmCostCalculator llmCostCalculator;

    @MockBean
    private SummarizationClient summarizationClient;

    // Week 3: both mocked the same way as summarizationClient, so no test in this class
    // (existing or new) ever makes a real Voyage/Haiku network call or spends a real
    // token. Stubbed with sane defaults in stubExternalCalls() below so every existing
    // Week 2 test keeps working unmodified; individual Week 3 tests re-stub/verify as
    // needed.
    @MockBean
    private VoyageEmbeddingClient voyageEmbeddingClient;

    @MockBean
    private HierarchicalSummaryClient hierarchicalSummaryClient;

    // Week 6: same mocking discipline as the other three LLM clients above -- no test in
    // this class ever makes a real feature-extraction call or spends a real token. Defaults
    // to an empty feature list (see stubExternalCalls() below) so every existing test's
    // MODULE_SUMMARY/REPO_SUMMARY-focused assertions are unaffected by this new pass; tests
    // that specifically care about feature extraction re-stub as needed.
    @MockBean
    private FeatureExtractionClient featureExtractionClient;

    @BeforeEach
    void stubExternalCalls() {
        when(voyageEmbeddingClient.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<float[]> vectors = texts.stream().map(t -> new float[CodeChunk.EMBEDDING_DIM]).toList();
            return new EmbeddingBatchResult(vectors, "voyage-code-3-test", texts.size() * 10);
        });
        when(hierarchicalSummaryClient.summarizeModule(anyString(), anyList()))
                .thenReturn(new SummaryResult("a module summary", "haiku-test", 20, 10));
        when(hierarchicalSummaryClient.summarizeRepository(anyString(), anyList()))
                .thenReturn(new SummaryResult("a repository summary", "haiku-test", 30, 15));
        when(featureExtractionClient.extractFeatures(anyString(), anyString(), anyList()))
                .thenReturn(new FeatureExtractionResult(List.of(), "haiku-test", 5, 2));
    }

    @Test
    void firstRunCreatesSourceFilesChunksSummariesAndLlmCallLogs(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        copySampleRepo(repoDir);
        String identifier = LocalPathSource.identifierFor(repoDir);

        IndexingResult result = indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        assertThat(result.processed()).isEqualTo(SAMPLE_REPO_FILE_COUNT);
        assertThat(result.skipped()).isZero();
        assertThat(result.failed()).isZero();

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(repository.getLastIndexedAt()).isNotNull();
        assertThat(repository.getCreatedAt()).isNotNull();
        assertThat(repository.getUpdatedAt()).isNotNull();

        List<SourceFile> files = sourceFileRepository.findByRepositoryId(repository.getId());
        assertThat(files).hasSize(SAMPLE_REPO_FILE_COUNT);
        for (SourceFile file : files) {
            assertThat(file.getContentHash()).hasSize(64);
            assertThat(fileSummaryRepository.findAll().stream()
                    .anyMatch(s -> s.getSourceFile().getId().equals(file.getId()))).isTrue();
            assertThat(codeChunkRepository.findAll().stream()
                    .anyMatch(c -> c.getSourceFile().getId().equals(file.getId()))).isTrue();
        }

        verify(summarizationClient, times(SAMPLE_REPO_FILE_COUNT))
                .summarizeFile(anyString(), any(), anyString());
        List<LlmCallLog> logsForRepo = llmCallLogRepository.findAll().stream()
                .filter(log -> log.getRepository() != null && log.getRepository().getId().equals(repository.getId()))
                .toList();
        // Week 3 adds two more purposes on top of Week 2's FILE_SUMMARY (design §2.g):
        // one EMBEDDING call per file (all 5 sample files produce at least one chunk) and
        // one MODULE_SUMMARY call (the flat sample repo is a single "" module) plus one
        // REPO_SUMMARY call, both on first index.
        assertThat(logsForRepo.stream().filter(l -> "FILE_SUMMARY".equals(l.getPurpose())).count())
                .isEqualTo(SAMPLE_REPO_FILE_COUNT);
        assertThat(logsForRepo.stream().filter(l -> "EMBEDDING".equals(l.getPurpose())).count())
                .isEqualTo(SAMPLE_REPO_FILE_COUNT);
        assertThat(logsForRepo.stream().filter(l -> "MODULE_SUMMARY".equals(l.getPurpose())).count())
                .isEqualTo(1);
        assertThat(logsForRepo.stream().filter(l -> "REPO_SUMMARY".equals(l.getPurpose())).count())
                .isEqualTo(1);
        // Week 6: feature extraction fires once, right after the repo summary that was just
        // (re)written (design doc week6-feature-sections.md §②C) -- default stub returns no
        // features, but the call (and hence the log row) still happens exactly once.
        assertThat(logsForRepo.stream().filter(l -> "FEATURE_EXTRACTION".equals(l.getPurpose())).count())
                .isEqualTo(1);
        assertThat(logsForRepo).allSatisfy(l -> assertThat(l.getEstimatedCost()).isNull()); // deferred to W4
    }

    @Test
    void secondRunWithNoChangesSkipsEverythingAndMakesNoNewLlmCalls(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        copySampleRepo(repoDir);
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));
        IndexingResult second = indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        assertThat(second.processed()).isZero();
        assertThat(second.skipped()).isEqualTo(SAMPLE_REPO_FILE_COUNT);
        assertThat(second.failed()).isZero();

        // Still only the first run's worth of calls — the hash-skip prevented any new ones.
        verify(summarizationClient, times(SAMPLE_REPO_FILE_COUNT))
                .summarizeFile(anyString(), any(), anyString());
        // Week 3's core cost-defense assertions (design R2/R7): a fully-unchanged reindex
        // must not re-embed already-embedded chunks, and must not regenerate module/repo
        // summaries that already exist. Both stay at the first run's counts, not double.
        verify(voyageEmbeddingClient, times(SAMPLE_REPO_FILE_COUNT)).embed(anyList());
        verify(hierarchicalSummaryClient, times(1)).summarizeModule(anyString(), anyList());
        verify(hierarchicalSummaryClient, times(1)).summarizeRepository(anyString(), anyList());
        // Week 6: feature extraction shares the repo-summary regeneration trigger (design
        // §②C) -- a fully-unchanged reindex must make zero feature-extraction calls too.
        verify(featureExtractionClient, times(1)).extractFeatures(anyString(), anyString(), anyList());
    }

    @Test
    void changedFileIsResummarizedWhileUnchangedFilesAreSkipped(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        copySampleRepo(repoDir);
        String identifier = LocalPathSource.identifierFor(repoDir);
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        SourceFile before = sourceFileRepository.findByRepositoryIdAndPath(repository.getId(), "Calculator.java")
                .orElseThrow();
        String hashBefore = before.getContentHash();
        Long summaryIdBefore = fileSummaryRepository.findAll().stream()
                .filter(s -> s.getSourceFile().getId().equals(before.getId()))
                .findFirst().orElseThrow().getId();

        Files.writeString(repoDir.resolve("Calculator.java"),
                "package sample;\npublic class Calculator { public int multiply(int a, int b) { return a * b; } }\n");

        IndexingResult second = indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        assertThat(second.processed()).isEqualTo(1);
        assertThat(second.skipped()).isEqualTo(SAMPLE_REPO_FILE_COUNT - 1);

        SourceFile after = sourceFileRepository.findByRepositoryIdAndPath(repository.getId(), "Calculator.java")
                .orElseThrow();
        assertThat(after.getContentHash()).isNotEqualTo(hashBefore);
        assertThat(after.getId()).isEqualTo(before.getId()); // same row, updated in place

        List<FileSummary> summariesForFile = fileSummaryRepository.findAll().stream()
                .filter(s -> s.getSourceFile().getId().equals(after.getId()))
                .toList();
        assertThat(summariesForFile).hasSize(1); // old summary replaced, not duplicated
        assertThat(summariesForFile.get(0).getId()).isNotEqualTo(summaryIdBefore);

        // Gap the original test left open: it inferred "unchanged files are skipped" only
        // from the aggregate processed/skipped counters, never from the mock itself. Prove
        // directly that an unchanged file's path was NOT sent to the LLM a second time —
        // across both runs combined it must have been called exactly once.
        verify(summarizationClient, times(1)).summarizeFile(eq("utils.py"), any(), anyString());
        verify(summarizationClient, times(2)).summarizeFile(eq("Calculator.java"), any(), anyString());

        // Week 3: the sample repo is flat (every file lives in the "" root module), so
        // one changed file makes that module "changed" -> its module summary AND the
        // repository summary are regenerated a second time (design §2.e's incremental
        // rule, positive case: this is NOT the "fully unchanged" no-op path).
        verify(hierarchicalSummaryClient, times(2)).summarizeModule(eq(""), anyList());
        verify(hierarchicalSummaryClient, times(2)).summarizeRepository(anyString(), anyList());
    }

    @Test
    void deletedFileIsRemovedFromDbOnReindex(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        copySampleRepo(repoDir);
        String identifier = LocalPathSource.identifierFor(repoDir);
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        SourceFile toDelete = sourceFileRepository.findByRepositoryIdAndPath(repository.getId(), "config.txt")
                .orElseThrow();
        Files.delete(repoDir.resolve("config.txt"));

        IndexingResult second = indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        assertThat(second.deleted()).isEqualTo(1);
        assertThat(sourceFileRepository.findById(toDelete.getId())).isEmpty();
        assertThat(codeChunkRepository.findAll().stream()
                .noneMatch(c -> c.getSourceFile().getId().equals(toDelete.getId()))).isTrue();
        // The original test only checked code_chunk cascade; file_summary has its own
        // ON DELETE CASCADE FK and must be verified independently, not assumed.
        assertThat(fileSummaryRepository.findAll().stream()
                .noneMatch(s -> s.getSourceFile().getId().equals(toDelete.getId()))).isTrue();

        // Week 3: a deletion-only change (no file was reprocessed) still changes the ""
        // root module's membership, so its summary must be regenerated too — proves the
        // deletedPaths -> changedModules wiring in IndexingService, not just the
        // processFile -> changedModules path already covered by the test above.
        verify(hierarchicalSummaryClient, times(2)).summarizeModule(eq(""), anyList());
    }

    @Test
    void pipelineLevelFailureMarksRepositoryFailed() {
        RepositorySource failingSource = failingSourceWithMessage("boom");
        String identifier = "local:does-not-matter-" + System.nanoTime();

        assertThatThrownBy(() -> indexingService.indexRepository(identifier, failingSource))
                .isInstanceOf(IndexingException.class);

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.FAILED);
        // Week 6 (design doc week6-indexing-status.md §②A): "boom" matches none of
        // IndexingFailureMessages' known patterns -> generic fallback sentence, and
        // critically NOT the raw "boom" text itself.
        assertThat(repository.getErrorMessage())
                .isEqualTo("인덱싱 중 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.");
    }

    // --- Week 6: repository.errorMessage set on FAILED, cleared on the next reindex
    // attempt (design doc week6-indexing-status.md §②A/§⑥.1) ---

    @Test
    void pipelineFailureWithANotFoundStyleMessageSetsTheNotFoundOrPrivateErrorMessage() {
        RepositorySource failingSource = failingSourceWithMessage(
                "git clone failed (exit 128): remote: Repository not found.");
        String identifier = "local:not-found-" + System.nanoTime();

        assertThatThrownBy(() -> indexingService.indexRepository(identifier, failingSource))
                .isInstanceOf(IndexingException.class);

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getErrorMessage()).isEqualTo(
                "Git 클론 실패 — 레포를 찾을 수 없습니다 (존재하지 않거나 private일 수 있음)");
    }

    @Test
    void pipelineFailureWithATimeoutStyleMessageSetsTheTimeoutErrorMessage() {
        RepositorySource failingSource = failingSourceWithMessage(
                "git clone timed out after 60s for https://example.com/x.git");
        String identifier = "local:timeout-" + System.nanoTime();

        assertThatThrownBy(() -> indexingService.indexRepository(identifier, failingSource))
                .isInstanceOf(IndexingException.class);

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getErrorMessage())
                .isEqualTo("Git 클론 시간 초과 — 저장소가 너무 크거나 네트워크가 느립니다");
    }

    @Test
    void pipelineFailureWithANetworkStyleMessageSetsTheNetworkErrorMessage() {
        RepositorySource failingSource = failingSourceWithMessage("Could not resolve host: github.com");
        String identifier = "local:network-" + System.nanoTime();

        assertThatThrownBy(() -> indexingService.indexRepository(identifier, failingSource))
                .isInstanceOf(IndexingException.class);

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getErrorMessage()).isEqualTo("네트워크 오류로 레포에 연결할 수 없습니다");
    }

    @Test
    void aSuccessfulReindexAfterAFailureClearsThePreviousErrorMessage(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        String identifier = "local:recovers-" + System.nanoTime();
        RepositorySource failingSource = failingSourceWithMessage("Repository not found.");

        assertThatThrownBy(() -> indexingService.indexRepository(identifier, failingSource))
                .isInstanceOf(IndexingException.class);
        Repository afterFailure = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(afterFailure.getStatus()).isEqualTo(RepositoryStatus.FAILED);
        assertThat(afterFailure.getErrorMessage()).isNotNull();

        copySampleRepo(repoDir);
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository afterRecovery = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(afterRecovery.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(afterRecovery.getErrorMessage()).isNull();
    }

    private static RepositorySource failingSourceWithMessage(String message) {
        return new RepositorySource() {
            @Override
            public Path resolveLocalDirectory() throws IOException {
                throw new IOException(message);
            }
        };
    }

    @Test
    void perFileFailureIsSkippedWithoutFailingTheWholeRepository(@TempDir Path repoDir) throws Exception {
        copySampleRepo(repoDir);
        when(summarizationClient.summarizeFile(eq("Calculator.java"), any(), anyString()))
                .thenThrow(new RuntimeException("simulated LLM failure"));
        when(summarizationClient.summarizeFile(argThatNotEquals("Calculator.java"), any(), anyString()))
                .thenReturn(new SummaryResult("ok", "haiku-test", 10, 5));
        String identifier = LocalPathSource.identifierFor(repoDir);

        IndexingResult result = indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        assertThat(result.failed()).isEqualTo(1);
        assertThat(result.processed()).isEqualTo(SAMPLE_REPO_FILE_COUNT - 1);

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(sourceFileRepository.findByRepositoryIdAndPath(repository.getId(), "Calculator.java"))
                .isEmpty();
    }

    @Test
    void blankSummaryIsTreatedAsAPerFileFailureAndDoesNotAbortTheRun(@TempDir Path repoDir) throws Exception {
        // Fix for the W2 review's correctness finding: a whitespace-only Haiku response
        // must not be persisted as an empty file_summary row (W3 RAG would otherwise index
        // it as if it were real content). It follows the same per-file failure isolation as
        // any other per-file error: the run continues, the file is left unwritten.
        copySampleRepo(repoDir);
        when(summarizationClient.summarizeFile(eq("Calculator.java"), any(), anyString()))
                .thenReturn(new SummaryResult("   ", "haiku-test", 10, 5));
        when(summarizationClient.summarizeFile(argThatNotEquals("Calculator.java"), any(), anyString()))
                .thenReturn(new SummaryResult("ok", "haiku-test", 10, 5));
        String identifier = LocalPathSource.identifierFor(repoDir);

        IndexingResult result = indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        assertThat(result.failed()).isEqualTo(1);
        assertThat(result.processed()).isEqualTo(SAMPLE_REPO_FILE_COUNT - 1);

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(sourceFileRepository.findByRepositoryIdAndPath(repository.getId(), "Calculator.java"))
                .isEmpty();
        assertThat(fileSummaryRepository.findAll().stream()
                .noneMatch(s -> s.getSummaryText().isBlank())).isTrue();

        // design doc indexing-failure-cost-accounting.md §②D: the blank summary still cost
        // real tokens (SummaryResult("   ", "haiku-test", 10, 5)) -- that usage must be
        // recorded, not silently discarded, even though no file/summary row was written.
        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "FILE_SUMMARY_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).hasSize(1);
        assertThat(failedLogs.get(0).getModel()).isEqualTo("haiku-test");
        assertThat(failedLogs.get(0).getInputTokens()).isEqualTo(10);
        assertThat(failedLogs.get(0).getOutputTokens()).isEqualTo(5);
    }

    @Test
    void llmUpstreamExceptionWithUsageFromSummarizeFileIsRecordedAsAFailedFileSummaryCall(
            @TempDir Path repoDir) throws Exception {
        // Same scenario as blankSummaryIsTreatedAsAPerFileFailureAndDoesNotAbortTheRun, but
        // the exception now comes directly from the client (e.g. HaikuSummaryClient's own
        // "no usable text content" throw) instead of IndexingService's own blank-text check
        // -- both must land in the same FILE_SUMMARY_FAILED bucket (design §④'s accepted
        // "can't tell client vs. caller apart from the report" simplification).
        copySampleRepo(repoDir);
        when(summarizationClient.summarizeFile(eq("Calculator.java"), any(), anyString()))
                .thenThrow(new com.codelearn.llm.LlmUpstreamException(
                        "no usable text content", "FILE_SUMMARY_FAILED", "haiku-test", 42, 7));
        when(summarizationClient.summarizeFile(argThatNotEquals("Calculator.java"), any(), anyString()))
                .thenReturn(new SummaryResult("ok", "haiku-test", 10, 5));
        String identifier = LocalPathSource.identifierFor(repoDir);

        IndexingResult result = indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        assertThat(result.failed()).isEqualTo(1);
        // Isolation, demonstrated with the real multi-file sample repo (not just a single
        // file that happens to fail): the other SAMPLE_REPO_FILE_COUNT-1 files must still be
        // processed and persisted normally in the same run (qa-tester audit item "격리 엣지").
        assertThat(result.processed()).isEqualTo(SAMPLE_REPO_FILE_COUNT - 1);
        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(sourceFileRepository.findByRepositoryIdAndPath(repository.getId(), "Calculator.java"))
                .isEmpty();
        assertThat(sourceFileRepository.findByRepositoryId(repository.getId()))
                .hasSize(SAMPLE_REPO_FILE_COUNT - 1);

        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "FILE_SUMMARY_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).hasSize(1);
        assertThat(failedLogs.get(0).getInputTokens()).isEqualTo(42);
        assertThat(failedLogs.get(0).getOutputTokens()).isEqualTo(7);
    }

    @Test
    void perFileFailureWithoutUsageStillRecordsNoFailedCallLog(@TempDir Path repoDir) throws Exception {
        // Regression guard for perFileFailureIsSkippedWithoutFailingTheWholeRepository's
        // RuntimeException(no usage) case -- must remain zero rows, not accidentally start
        // logging a FILE_SUMMARY_FAILED row with fabricated/null usage.
        copySampleRepo(repoDir);
        when(summarizationClient.summarizeFile(eq("Calculator.java"), any(), anyString()))
                .thenThrow(new RuntimeException("simulated LLM failure"));
        when(summarizationClient.summarizeFile(argThatNotEquals("Calculator.java"), any(), anyString()))
                .thenReturn(new SummaryResult("ok", "haiku-test", 10, 5));
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "FILE_SUMMARY_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).isEmpty();
    }

    // --- Gap-closing tests added by qa-tester ---

    @Test
    void fileContentOverTheCharLimitIsTruncatedBeforeBeingSentToTheLlm(@TempDir Path repoDir) throws Exception {
        // The 6000-char input cap (design §2.d, R1 "token blowup defense") was never
        // asserted anywhere — every existing test used tiny sample-repo files and only
        // matched the LLM call with anyString(). Capture the real argument and check it.
        stubSummaries();
        String oversizedContent = "a".repeat(6001);
        Files.writeString(repoDir.resolve("Big.txt"), oversizedContent);
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
        verify(summarizationClient).summarizeFile(eq("Big.txt"), any(), contentCaptor.capture());
        assertThat(contentCaptor.getValue()).hasSize(6000);
        assertThat(contentCaptor.getValue()).isEqualTo(oversizedContent.substring(0, 6000));
    }

    @Test
    void fileContentExactlyAtTheCharLimitIsNotTruncated(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        String exactContent = "b".repeat(6000);
        Files.writeString(repoDir.resolve("Exact.txt"), exactContent);
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        ArgumentCaptor<String> contentCaptor = ArgumentCaptor.forClass(String.class);
        verify(summarizationClient).summarizeFile(eq("Exact.txt"), any(), contentCaptor.capture());
        assertThat(contentCaptor.getValue()).isEqualTo(exactContent);
    }

    @Test
    void llmCallLogPersistsModelAndTokenCountsFromTheSummaryResult(@TempDir Path repoDir) throws Exception {
        // firstRunCreatesSourceFilesChunksSummariesAndLlmCallLogs only asserted the LOG
        // COUNT, never that the recorded model/input/output token fields actually reflect
        // what the LLM call returned — the field-mapping in FileIndexWriter was untested.
        when(summarizationClient.summarizeFile(anyString(), any(), anyString()))
                .thenReturn(new SummaryResult("a short summary", "haiku-test-model", 777, 88));
        Files.writeString(repoDir.resolve("One.java"), "public class One {}\n");
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        List<LlmCallLog> logs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                // Week 3 adds EMBEDDING/MODULE_SUMMARY/REPO_SUMMARY rows for the same
                // repository on this same run; this test is specifically about the
                // FILE_SUMMARY row's field-mapping, so scope down to it.
                .filter(l -> "FILE_SUMMARY".equals(l.getPurpose()))
                .toList();
        assertThat(logs).hasSize(1);
        LlmCallLog logEntry = logs.get(0);
        assertThat(logEntry.getModel()).isEqualTo("haiku-test-model");
        assertThat(logEntry.getInputTokens()).isEqualTo(777);
        assertThat(logEntry.getOutputTokens()).isEqualTo(88);
        // "haiku-test-model" has no llm.pricing.models entry (it is a fake test-only
        // model string, not one of the real configured model ids) -- LlmCostCalculator's
        // graceful "unknown model" path is what yields null here (Week 4c), not an
        // unwired feature. See estimatedCostIsPopulatedForFileSummaryEmbeddingModuleAnd
        // RepoSummaryWhenTheModelIsKnownToPricing below for the non-null/correct case.
        assertThat(logEntry.getEstimatedCost()).isNull();
        assertThat(logEntry.getPurpose()).isEqualTo("FILE_SUMMARY");
    }

    @Test
    void estimatedCostIsPopulatedForFileSummaryEmbeddingModuleAndRepoSummaryWhenTheModelIsKnownToPricing(
            @TempDir Path repoDir) throws Exception {
        // Re-stub all four external calls with the REAL default model ids (application
        // .yml's anthropic.haiku-model / voyage.model defaults, which llm.pricing.models
        // is keyed on) instead of stubExternalCalls()'s fake "-test" suffixed strings, so
        // LlmCostCalculator finds a pricing entry for every one of the four purposes this
        // run writes (design doc week4-generation-async.md §2.f, Week 4c).
        when(summarizationClient.summarizeFile(anyString(), any(), anyString()))
                .thenReturn(new SummaryResult("a short summary", "claude-haiku-4-5-20251001", 100_000, 20_000));
        when(voyageEmbeddingClient.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<float[]> vectors = texts.stream().map(t -> new float[CodeChunk.EMBEDDING_DIM]).toList();
            return new EmbeddingBatchResult(vectors, "voyage-code-3", 50_000);
        });
        when(hierarchicalSummaryClient.summarizeModule(anyString(), anyList()))
                .thenReturn(new SummaryResult("a module summary", "claude-haiku-4-5-20251001", 20_000, 4_000));
        when(hierarchicalSummaryClient.summarizeRepository(anyString(), anyList()))
                .thenReturn(new SummaryResult("a repository summary", "claude-haiku-4-5-20251001", 30_000, 6_000));
        Files.writeString(repoDir.resolve("One.java"), "public class One {}\n");
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        List<LlmCallLog> logs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .toList();

        LlmCallLog fileSummaryLog = logs.stream().filter(l -> "FILE_SUMMARY".equals(l.getPurpose())).findFirst().orElseThrow();
        assertThat(fileSummaryLog.getEstimatedCost())
                .isNotNull()
                .isEqualTo(llmCostCalculator.estimate("claude-haiku-4-5-20251001", 100_000, 20_000));

        LlmCallLog embeddingLog = logs.stream().filter(l -> "EMBEDDING".equals(l.getPurpose())).findFirst().orElseThrow();
        assertThat(embeddingLog.getEstimatedCost())
                .isNotNull()
                .isEqualTo(llmCostCalculator.estimate("voyage-code-3", 50_000, null));

        LlmCallLog moduleLog = logs.stream().filter(l -> "MODULE_SUMMARY".equals(l.getPurpose())).findFirst().orElseThrow();
        assertThat(moduleLog.getEstimatedCost())
                .isNotNull()
                .isEqualTo(llmCostCalculator.estimate("claude-haiku-4-5-20251001", 20_000, 4_000));

        LlmCallLog repoLog = logs.stream().filter(l -> "REPO_SUMMARY".equals(l.getPurpose())).findFirst().orElseThrow();
        assertThat(repoLog.getEstimatedCost())
                .isNotNull()
                .isEqualTo(llmCostCalculator.estimate("claude-haiku-4-5-20251001", 30_000, 6_000));
    }

    @Test
    void emptyFileStillGetsASourceFileAndSummaryRowButNoChunks(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        Files.writeString(repoDir.resolve("empty.py"), "");
        String identifier = LocalPathSource.identifierFor(repoDir);

        IndexingResult result = indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        assertThat(result.processed()).isEqualTo(1);
        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        SourceFile file = sourceFileRepository.findByRepositoryIdAndPath(repository.getId(), "empty.py")
                .orElseThrow();
        assertThat(fileSummaryRepository.findAll().stream()
                .anyMatch(s -> s.getSourceFile().getId().equals(file.getId()))).isTrue();
        assertThat(codeChunkRepository.findAll().stream()
                .noneMatch(c -> c.getSourceFile().getId().equals(file.getId()))).isTrue();
    }

    @Test
    void indexingViaGitCloneSourceProcessesFilesAndRemovesTheTempCloneAfterwards(@TempDir Path workspace)
            throws Exception {
        // No existing test exercises the real GitCloneSource glued into IndexingService end
        // to end — GitCloneSourceTest only tests GitCloneSource in isolation. This proves
        // the full pipeline works with it AND that IndexingService's finally-block cleanup
        // actually removes the clone directory (design §2.e / R9 "no source survives past
        // the run"), using a purely local file:// origin so no network is touched.
        stubSummaries();
        Path origin = workspace.resolve("origin");
        Files.createDirectories(origin);
        runGit(origin, "init", "-q");
        runGit(origin, "config", "user.email", "test@example.com");
        runGit(origin, "config", "user.name", "Test");
        Files.writeString(origin.resolve("Main.java"), "public class Main {}\n");
        runGit(origin, "add", ".");
        runGit(origin, "commit", "-q", "-m", "init");

        GitCloneSource gitCloneSource = new GitCloneSource(origin.toUri().toString());
        Path[] capturedClonePath = new Path[1];
        RepositorySource capturingSource = new RepositorySource() {
            @Override
            public Path resolveLocalDirectory() throws IOException {
                capturedClonePath[0] = gitCloneSource.resolveLocalDirectory();
                return capturedClonePath[0];
            }

            @Override
            public void cleanup() {
                gitCloneSource.cleanup();
            }
        };
        String identifier = GitCloneSource.identifierFor(origin.toUri().toString()) + "-" + System.nanoTime();

        IndexingResult result = indexingService.indexRepository(identifier, capturingSource);

        assertThat(result.processed()).isEqualTo(1);
        assertThat(capturedClonePath[0]).isNotNull();
        assertThat(Files.exists(capturedClonePath[0])).isFalse();
    }

    @Test
    void gitCloneFailureThroughIndexingServiceMarksRepositoryFailed() {
        // GitCloneSourceTest already proves GitCloneSource itself throws IOException and
        // self-cleans on a bad URL, but the real IndexingService+GitCloneSource failure
        // interaction (R10) was only exercised via a synthetic stand-in RepositorySource
        // in pipelineLevelFailureMarksRepositoryFailed, never with the actual production
        // GitCloneSource implementation.
        GitCloneSource failingSource =
                new GitCloneSource("file:///this/path/definitely/does/not/exist-" + System.nanoTime());
        String identifier = "qa-gitclone-failure-" + System.nanoTime();

        assertThatThrownBy(() -> indexingService.indexRepository(identifier, failingSource))
                .isInstanceOf(IndexingException.class);

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.FAILED);
    }

    // --- Week 3 tests added by agent-a-coder (embedding backfill + hierarchical summary) ---

    @Test
    void embeddingBackfillSendsOneVoyageCallPerFileAndEveryChunkEndsUpEmbedded(@TempDir Path repoDir)
            throws Exception {
        stubSummaries();
        copySampleRepo(repoDir);
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        // All 5 sample-repo files produce at least one chunk (design §2.d: one Voyage
        // call per file, chunks batched together within that call).
        verify(voyageEmbeddingClient, times(SAMPLE_REPO_FILE_COUNT)).embed(anyList());
        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        List<Long> fileIds = sourceFileRepository.findByRepositoryId(repository.getId()).stream()
                .map(SourceFile::getId).toList();
        List<CodeChunk> chunksForThisRepo = codeChunkRepository.findAll().stream()
                .filter(c -> fileIds.contains(c.getSourceFile().getId()))
                .toList();
        assertThat(chunksForThisRepo).isNotEmpty();
        assertThat(chunksForThisRepo)
                .allSatisfy(c -> assertThat(c.getEmbedding()).hasSize(CodeChunk.EMBEDDING_DIM));
    }

    @Test
    void reindexHealsPreExistingNullEmbeddingChunksEvenWhenTheFileItselfIsUnchanged(@TempDir Path repoDir)
            throws Exception {
        // Design §7 open-decision #7's stated side effect: the backfill pass also heals
        // Week-2-era (pre-Week-3) chunks whose embedding was never filled, on the very
        // next reindex, even though the file's content (and hence its hash) never changed.
        stubSummaries();
        copySampleRepo(repoDir);
        String identifier = LocalPathSource.identifierFor(repoDir);
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        List<Long> fileIds = sourceFileRepository.findByRepositoryId(repository.getId()).stream()
                .map(SourceFile::getId).toList();
        CodeChunk chunkToNull = codeChunkRepository.findAll().stream()
                .filter(c -> fileIds.contains(c.getSourceFile().getId()))
                .findFirst().orElseThrow();
        Long nulledChunkId = chunkToNull.getId();
        chunkToNull.setEmbedding(null);
        codeChunkRepository.save(chunkToNull);

        IndexingResult second = indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        assertThat(second.processed()).isZero(); // no file content changed
        // One extra embed() call beyond the first run's SAMPLE_REPO_FILE_COUNT, for the
        // single file whose chunk we manually nulled out.
        verify(voyageEmbeddingClient, times(SAMPLE_REPO_FILE_COUNT + 1)).embed(anyList());
        CodeChunk healed = codeChunkRepository.findById(nulledChunkId).orElseThrow();
        assertThat(healed.getEmbedding()).hasSize(CodeChunk.EMBEDDING_DIM);
    }

    @Test
    void embeddingDimensionMismatchFailsOnlyThatFileNotTheWholeRepository(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        Files.writeString(repoDir.resolve("Bad.java"), "public class Bad {}\n");
        Files.writeString(repoDir.resolve("Good.java"), "public class Good {}\n");
        when(voyageEmbeddingClient.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            if (texts.stream().anyMatch(t -> t.contains("Bad"))) {
                // Wrong dimension (design R3: fail-fast, never silently persist a
                // wrong-shaped vector).
                return new EmbeddingBatchResult(List.of(new float[10]), "voyage-test", 5);
            }
            List<float[]> vectors = texts.stream().map(t -> new float[CodeChunk.EMBEDDING_DIM]).toList();
            return new EmbeddingBatchResult(vectors, "voyage-test", texts.size() * 10);
        });
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY); // not FAILED
        SourceFile badFile = sourceFileRepository.findByRepositoryIdAndPath(repository.getId(), "Bad.java")
                .orElseThrow();
        SourceFile goodFile = sourceFileRepository.findByRepositoryIdAndPath(repository.getId(), "Good.java")
                .orElseThrow();
        assertThat(codeChunkRepository.findAll().stream()
                .filter(c -> c.getSourceFile().getId().equals(badFile.getId())))
                .allSatisfy(c -> assertThat(c.getEmbedding()).isNull());
        assertThat(codeChunkRepository.findAll().stream()
                .filter(c -> c.getSourceFile().getId().equals(goodFile.getId())))
                .allSatisfy(c -> assertThat(c.getEmbedding()).hasSize(CodeChunk.EMBEDDING_DIM));

        // design doc indexing-failure-cost-accounting.md §③-1: runEmbeddingBackfill's catch
        // is deliberately NOT wired to any *_FAILED accounting (VoyageEmbeddingClient never
        // throws LlmUpstreamException, out of scope for this slice) -- proves that decision
        // doesn't silently create a dead branch that happens to fire anyway, and that no
        // *_FAILED row of any purpose leaks out of an embedding-only failure.
        assertThat(llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> l.getPurpose() != null && l.getPurpose().endsWith("_FAILED")))
                .isEmpty();
    }

    @Test
    void hierarchicalSummaryPassGroupsFilesByImmediateParentDirectoryAsTheModule(@TempDir Path repoDir)
            throws Exception {
        stubSummaries();
        Files.createDirectories(repoDir.resolve("moduleA"));
        Files.createDirectories(repoDir.resolve("moduleB"));
        Files.writeString(repoDir.resolve("RootFile.java"), "public class RootFile {}\n");
        Files.writeString(repoDir.resolve("moduleA/FileA.java"), "public class FileA {}\n");
        Files.writeString(repoDir.resolve("moduleB/FileB.java"), "public class FileB {}\n");
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        // Root files fall into the "" pseudo-module; each subdirectory is its own module
        // (design §2.e — module boundary = immediate parent directory).
        verify(hierarchicalSummaryClient, times(1)).summarizeModule(eq(""), anyList());
        verify(hierarchicalSummaryClient, times(1)).summarizeModule(eq("moduleA"), anyList());
        verify(hierarchicalSummaryClient, times(1)).summarizeModule(eq("moduleB"), anyList());
        verify(hierarchicalSummaryClient, times(1)).summarizeRepository(anyString(), anyList());

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(moduleSummaryRepository.findByRepositoryId(repository.getId()))
                .extracting(ModuleSummary::getModulePath)
                .containsExactlyInAnyOrder("", "moduleA", "moduleB");
    }

    @Test
    void changingOnlyOneModuleRegeneratesOnlyThatModulesSummaryNotSiblingModules(@TempDir Path repoDir)
            throws Exception {
        stubSummaries();
        Files.createDirectories(repoDir.resolve("moduleA"));
        Files.createDirectories(repoDir.resolve("moduleB"));
        Files.writeString(repoDir.resolve("moduleA/FileA.java"), "public class FileA {}\n");
        Files.writeString(repoDir.resolve("moduleB/FileB.java"), "public class FileB {}\n");
        String identifier = LocalPathSource.identifierFor(repoDir);
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Files.writeString(repoDir.resolve("moduleA/FileA.java"), "public class FileA { void changed() {} }\n");
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        verify(hierarchicalSummaryClient, times(2)).summarizeModule(eq("moduleA"), anyList());
        // moduleB was never touched by either run -> still just the first run's call.
        verify(hierarchicalSummaryClient, times(1)).summarizeModule(eq("moduleB"), anyList());
        // The repository summary DOES regenerate, since some module changed.
        verify(hierarchicalSummaryClient, times(2)).summarizeRepository(anyString(), anyList());
    }

    @Test
    void deletingTheLastFileInAModuleDeletesItsOrphanedModuleSummary(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        Files.createDirectories(repoDir.resolve("moduleA"));
        Files.writeString(repoDir.resolve("moduleA/FileA.java"), "public class FileA {}\n");
        Files.writeString(repoDir.resolve("Root.java"), "public class Root {}\n");
        String identifier = LocalPathSource.identifierFor(repoDir);
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));
        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), "moduleA"))
                .isPresent();

        Files.delete(repoDir.resolve("moduleA/FileA.java"));
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), "moduleA"))
                .isEmpty();
    }

    @Test
    void moduleSummaryFailureIsIsolatedAndDoesNotAbortTheRun(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        Files.createDirectories(repoDir.resolve("moduleA"));
        Files.createDirectories(repoDir.resolve("moduleB"));
        Files.writeString(repoDir.resolve("moduleA/FileA.java"), "public class FileA {}\n");
        Files.writeString(repoDir.resolve("moduleB/FileB.java"), "public class FileB {}\n");
        when(hierarchicalSummaryClient.summarizeModule(eq("moduleA"), anyList()))
                .thenThrow(new RuntimeException("simulated Haiku failure"));
        when(hierarchicalSummaryClient.summarizeModule(eq("moduleB"), anyList()))
                .thenReturn(new SummaryResult("module B summary", "haiku-test", 10, 5));
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY); // not FAILED
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), "moduleA"))
                .isEmpty();
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), "moduleB"))
                .isPresent();

        // Regression guard (design §③-2's "usage or nothing" rule): a RuntimeException with
        // no usage must still leave zero MODULE_SUMMARY_FAILED rows.
        assertThat(llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "MODULE_SUMMARY_FAILED".equals(l.getPurpose())))
                .isEmpty();
    }

    @Test
    void moduleSummaryFailureWithUsageIsRecordedAsAFailedModuleSummaryCall(@TempDir Path repoDir) throws Exception {
        // design doc indexing-failure-cost-accounting.md §②E: a module-summary call that
        // returned a response but with unusable content still consumed billed tokens.
        stubSummaries();
        Files.createDirectories(repoDir.resolve("moduleA"));
        Files.createDirectories(repoDir.resolve("moduleB"));
        Files.writeString(repoDir.resolve("moduleA/FileA.java"), "public class FileA {}\n");
        Files.writeString(repoDir.resolve("moduleB/FileB.java"), "public class FileB {}\n");
        when(hierarchicalSummaryClient.summarizeModule(eq("moduleA"), anyList()))
                .thenThrow(new com.codelearn.llm.LlmUpstreamException(
                        "no content", "MODULE_SUMMARY_FAILED", "haiku-test", 20, 0));
        when(hierarchicalSummaryClient.summarizeModule(eq("moduleB"), anyList()))
                .thenReturn(new SummaryResult("module B summary", "haiku-test", 10, 5));
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), "moduleA"))
                .isEmpty();
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), "moduleB"))
                .isPresent(); // isolation: sibling module unaffected

        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "MODULE_SUMMARY_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).hasSize(1);
        assertThat(failedLogs.get(0).getInputTokens()).isEqualTo(20);
        assertThat(failedLogs.get(0).getOutputTokens()).isEqualTo(0);
    }

    @Test
    void moduleSummaryBlankSummaryIsRecordedAsAFailedModuleSummaryCallAndNotPersisted(@TempDir Path repoDir)
            throws Exception {
        // backlog "모듈/레포 요약 공백 미검증" item (indexing-failure-cost-accounting.md §③-4):
        // mirrors moduleSummaryFailureWithUsageIsRecordedAsAFailedModuleSummaryCall, but the
        // client call itself succeeds (no throw) and merely returns a blank summaryText --
        // IndexingService's own guard, not the client's, must catch this.
        stubSummaries();
        Files.createDirectories(repoDir.resolve("moduleA"));
        Files.createDirectories(repoDir.resolve("moduleB"));
        Files.writeString(repoDir.resolve("moduleA/FileA.java"), "public class FileA {}\n");
        Files.writeString(repoDir.resolve("moduleB/FileB.java"), "public class FileB {}\n");
        when(hierarchicalSummaryClient.summarizeModule(eq("moduleA"), anyList()))
                .thenReturn(new SummaryResult("   ", "haiku-test", 20, 0));
        when(hierarchicalSummaryClient.summarizeModule(eq("moduleB"), anyList()))
                .thenReturn(new SummaryResult("module B summary", "haiku-test", 10, 5));
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY); // not FAILED
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), "moduleA"))
                .isEmpty();
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), "moduleB"))
                .isPresent(); // isolation: sibling module unaffected

        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "MODULE_SUMMARY_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).hasSize(1);
        assertThat(failedLogs.get(0).getInputTokens()).isEqualTo(20);
        assertThat(failedLogs.get(0).getOutputTokens()).isEqualTo(0);
    }

    @Test
    void moduleSummaryBlankOnReindexLeavesThePreviouslyStoredModuleSummaryUnchanged(@TempDir Path repoDir)
            throws Exception {
        // The write-skip-on-throw behavior must also protect a module that already has a
        // real summary from a *previous* index run -- a blank result on reindex must not
        // clobber it with nothing.
        stubSummaries();
        Files.createDirectories(repoDir.resolve("moduleA"));
        Files.writeString(repoDir.resolve("moduleA/FileA.java"), "public class FileA {}\n");
        when(hierarchicalSummaryClient.summarizeModule(eq("moduleA"), anyList()))
                .thenReturn(new SummaryResult("module A summary v1", "haiku-test", 20, 10));
        String identifier = LocalPathSource.identifierFor(repoDir);
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));
        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), "moduleA"))
                .get().extracting(ModuleSummary::getSummaryText).isEqualTo("module A summary v1");

        // Change the file so moduleA is "changed" again on reindex, forcing regeneration.
        Files.writeString(repoDir.resolve("moduleA/FileA.java"), "public class FileA { int x; }\n");
        when(hierarchicalSummaryClient.summarizeModule(eq("moduleA"), anyList()))
                .thenReturn(new SummaryResult(null, "haiku-test", 25, 0));

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), "moduleA"))
                .get().extracting(ModuleSummary::getSummaryText)
                .isEqualTo("module A summary v1"); // not overwritten with blank

        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "MODULE_SUMMARY_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).hasSize(1);
        assertThat(failedLogs.get(0).getInputTokens()).isEqualTo(25);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "\n\t"})
    void moduleSummaryEveryBlankVariantIsTreatedAsAFailedModuleSummaryCall(String blankText, @TempDir Path repoDir)
            throws Exception {
        // qa-tester audit item (a): the existing agent-a tests only exercised "   " and
        // null across two *different* tests, never proving null/""/whitespace-only all
        // hit the same isBlank() guard for the *module* branch specifically. Parameterized
        // so a future regression that special-cases e.g. only String::isEmpty (not
        // isBlank()) fails loudly here instead of only showing up for one variant.
        stubSummaries();
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        when(hierarchicalSummaryClient.summarizeModule(eq(""), anyList()))
                .thenReturn(new SummaryResult(blankText, "haiku-test", 20, 0));
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), ""))
                .isEmpty();
        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "MODULE_SUMMARY_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).hasSize(1);
        assertThat(failedLogs.get(0).getInputTokens()).isEqualTo(20);
    }

    @Test
    void moduleSummaryBlankWithoutAModelDoesNotRecordAFailedCallLog(@TempDir Path repoDir) throws Exception {
        // qa-tester audit item (b): the design comment on the guard asserts that a blank
        // *result* (as opposed to a thrown LlmUpstreamException) always carries a non-null
        // model in practice, so a failed-call row always gets logged. That assumption is
        // about the *real* HaikuHierarchicalSummaryClient's parsing order, not something
        // IndexingService itself enforces -- a test-double client is free to hand back
        // SummaryResult(blank, null, null, null) directly, exercising the hasUsage()==false
        // branch of the shared catch block. Must not throw/NPE and must not fabricate a
        // failed-call row with a null model.
        stubSummaries();
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        when(hierarchicalSummaryClient.summarizeModule(eq(""), anyList()))
                .thenReturn(new SummaryResult(null, null, null, null));
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), ""))
                .isEmpty();
        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "MODULE_SUMMARY_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).isEmpty();
    }

    @Test
    void moduleSummaryBlankFailureDoesNotPolluteTheRepositorySummaryInputs(@TempDir Path repoDir) throws Exception {
        // qa-tester audit item (d): moduleA's blank summary is never written, so the
        // repository-summary pass (which reads only the *persisted* module_summary rows,
        // per its own Javadoc) must proceed using moduleB's summary alone -- not crash, not
        // silently include a blank/stale entry for moduleA, and still successfully reach
        // feature extraction.
        stubSummaries();
        Files.createDirectories(repoDir.resolve("moduleA"));
        Files.createDirectories(repoDir.resolve("moduleB"));
        Files.writeString(repoDir.resolve("moduleA/FileA.java"), "public class FileA {}\n");
        Files.writeString(repoDir.resolve("moduleB/FileB.java"), "public class FileB {}\n");
        when(hierarchicalSummaryClient.summarizeModule(eq("moduleA"), anyList()))
                .thenReturn(new SummaryResult("", "haiku-test", 20, 0));
        when(hierarchicalSummaryClient.summarizeModule(eq("moduleB"), anyList()))
                .thenReturn(new SummaryResult("module B summary", "haiku-test", 10, 5));
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), "moduleA"))
                .isEmpty();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> repoSummaryInputCaptor = ArgumentCaptor.forClass(List.class);
        verify(hierarchicalSummaryClient).summarizeRepository(eq(identifier), repoSummaryInputCaptor.capture());
        // Exactly moduleB's summary, no trace of moduleA (blank or otherwise).
        assertThat(repoSummaryInputCaptor.getValue()).containsExactly("module B summary");

        // The repo-summary pass itself must still succeed end-to-end off that one input,
        // using the default (non-blank) stub from stubExternalCalls().
        assertThat(repository.getRepoSummaryText()).isEqualTo("a repository summary");
        verify(featureExtractionClient, times(1)).extractFeatures(anyString(), anyString(), anyList());
    }

    @Test
    void repeatedUnchangedReindexesNeverRepeatModuleOrRepoSummaryCalls(@TempDir Path repoDir) throws Exception {
        // Belt-and-suspenders around the "changedModules empty -> zero calls" rule across
        // more than one repeated no-op reindex (not just a single second run).
        stubSummaries();
        copySampleRepo(repoDir);
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        verify(hierarchicalSummaryClient, times(1)).summarizeModule(eq(""), anyList());
        verify(hierarchicalSummaryClient, times(1)).summarizeRepository(anyString(), anyList());
    }

    // --- Gap-closing tests added by qa-tester (Week 3 audit) ---

    @Test
    void hierarchicalSummaryModuleInputContainsChildSummariesNotRawFileContent(@TempDir Path repoDir)
            throws Exception {
        // Every existing hierarchical test only matches summarizeModule(eq(modulePath),
        // anyList()) without ever inspecting what's inside the list -- so the core
        // architecture invariant ("input is always the child summary, never raw
        // source", CLAUDE.md §4 / design §2.e) was asserted-by-mock-call-shape only,
        // never actually proven on real content. Prove it directly: a unique marker
        // string that only exists in the raw file content must never reach the
        // hierarchical client's input list.
        String rawSourceMarker = "RAW_SOURCE_MARKER_SHOULD_NEVER_REACH_HAIKU";
        when(summarizationClient.summarizeFile(anyString(), any(), anyString()))
                .thenReturn(new SummaryResult("clean file summary text", "haiku-test", 42, 12));
        Files.writeString(repoDir.resolve("Marker.java"),
                "public class Marker { String s = \"" + rawSourceMarker + "\"; }\n");
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> childSummariesCaptor = ArgumentCaptor.forClass(List.class);
        verify(hierarchicalSummaryClient).summarizeModule(eq(""), childSummariesCaptor.capture());
        List<String> childSummaries = childSummariesCaptor.getValue();
        assertThat(childSummaries).containsExactly("clean file summary text");
        assertThat(childSummaries).noneMatch(s -> s.contains(rawSourceMarker));
    }

    @Test
    void embeddingBatchSizeMismatchIsIsolatedAndDoesNotFailTheWholeRepository(@TempDir Path repoDir)
            throws Exception {
        // Distinct branch from embeddingDimensionMismatchFailsOnlyThatFileNotTheWholeRepository:
        // that test covers the per-vector dimension check; this covers the earlier
        // `result.embeddings().size() != chunks.size()` guard, which fires when Voyage
        // returns a genuinely truncated/partial batch (fewer vectors than chunks sent).
        // Requires a file with more than one chunk -- a >100-line file with an
        // unrecognized extension takes the fixed-window chunker path (100-line window,
        // 10-line overlap) and reliably produces 3 chunks.
        stubSummaries();
        String manyLines = java.util.stream.IntStream.range(0, 250)
                .mapToObj(i -> "line " + i)
                .collect(java.util.stream.Collectors.joining("\n"));
        Files.writeString(repoDir.resolve("Partial.dat"), manyLines);
        Files.writeString(repoDir.resolve("Good.java"), "public class Good {}\n");
        when(voyageEmbeddingClient.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            if (texts.size() > 1) {
                // Fewer embeddings returned than chunks requested (partial batch).
                return new EmbeddingBatchResult(
                        List.of(new float[CodeChunk.EMBEDDING_DIM]), "voyage-test", 5);
            }
            List<float[]> vectors = texts.stream().map(t -> new float[CodeChunk.EMBEDDING_DIM]).toList();
            return new EmbeddingBatchResult(vectors, "voyage-test", texts.size() * 10);
        });
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY); // not FAILED
        SourceFile partialFile = sourceFileRepository.findByRepositoryIdAndPath(repository.getId(), "Partial.dat")
                .orElseThrow();
        SourceFile goodFile = sourceFileRepository.findByRepositoryIdAndPath(repository.getId(), "Good.java")
                .orElseThrow();
        assertThat(codeChunkRepository.findAll()).filteredOn(c -> c.getSourceFile().getId().equals(partialFile.getId()))
                .hasSizeGreaterThan(1) // sanity: this file really did produce multiple chunks
                .allSatisfy(c -> assertThat(c.getEmbedding()).isNull()); // whole file's batch left unembedded
        assertThat(codeChunkRepository.findAll())
                .filteredOn(c -> c.getSourceFile().getId().equals(goodFile.getId()))
                .allSatisfy(c -> assertThat(c.getEmbedding()).hasSize(CodeChunk.EMBEDDING_DIM));
    }

    @Test
    void llmCallLogRecordsModelAndTokenCountsForEmbeddingModuleAndRepoSummaryPurposes(@TempDir Path repoDir)
            throws Exception {
        // firstRunCreatesSourceFilesChunksSummariesAndLlmCallLogs only checks the COUNT
        // of EMBEDDING/MODULE_SUMMARY/REPO_SUMMARY rows -- none of the three writer
        // methods (EmbeddingIndexWriter.writeEmbeddings, and
        // HierarchicalSummaryIndexWriter's writeModuleSummary/writeRepositorySummary)
        // had their model/input-token/output-token field-mapping actually verified.
        stubSummaries();
        when(voyageEmbeddingClient.embed(anyList())).thenReturn(
                new EmbeddingBatchResult(List.of(new float[CodeChunk.EMBEDDING_DIM]), "voyage-code-3-x", 111));
        when(hierarchicalSummaryClient.summarizeModule(anyString(), anyList()))
                .thenReturn(new SummaryResult("module summary", "haiku-module-x", 22, 33));
        when(hierarchicalSummaryClient.summarizeRepository(anyString(), anyList()))
                .thenReturn(new SummaryResult("repo summary", "haiku-repo-x", 44, 55));
        Files.writeString(repoDir.resolve("One.java"), "public class One {}\n");
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        List<LlmCallLog> logs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .toList();

        LlmCallLog embeddingLog =
                logs.stream().filter(l -> "EMBEDDING".equals(l.getPurpose())).findFirst().orElseThrow();
        assertThat(embeddingLog.getModel()).isEqualTo("voyage-code-3-x");
        assertThat(embeddingLog.getInputTokens()).isEqualTo(111);
        assertThat(embeddingLog.getOutputTokens()).isNull(); // no output-token concept for embeddings

        LlmCallLog moduleLog =
                logs.stream().filter(l -> "MODULE_SUMMARY".equals(l.getPurpose())).findFirst().orElseThrow();
        assertThat(moduleLog.getModel()).isEqualTo("haiku-module-x");
        assertThat(moduleLog.getInputTokens()).isEqualTo(22);
        assertThat(moduleLog.getOutputTokens()).isEqualTo(33);

        LlmCallLog repoLog =
                logs.stream().filter(l -> "REPO_SUMMARY".equals(l.getPurpose())).findFirst().orElseThrow();
        assertThat(repoLog.getModel()).isEqualTo("haiku-repo-x");
        assertThat(repoLog.getInputTokens()).isEqualTo(44);
        assertThat(repoLog.getOutputTokens()).isEqualTo(55);

        assertThat(logs).allSatisfy(l -> assertThat(l.getEstimatedCost()).isNull());
    }

    @Test
    void deletingAllFilesClearsTheStaleRepositorySummaryInsteadOfLeavingItStale(@TempDir Path repoDir)
            throws Exception {
        // Adversarial edge case: a repo where every file is deleted. Previously,
        // deleteOrphanedModuleSummaries() removed every module_summary row FIRST, and only
        // then did the regenerateRepoSummary branch re-query
        // moduleSummaryRepository.findByRepositoryId -- which was now empty, hitting
        // `if (moduleSummaries.isEmpty()) return;` without ever touching
        // repository.repo_summary_*. That left the repository with a stale summary
        // describing modules that no longer existed (with no FAILED/warning signal). This
        // was reported to agent-a-coder (see qa-tester's original report) and fixed: the
        // moduleSummaries.isEmpty() branch now clears repo_summary_* via
        // HierarchicalSummaryIndexWriter.clearRepositorySummary() instead of returning
        // with stale data.
        stubSummaries();
        java.util.concurrent.atomic.AtomicInteger repoSummaryCounter = new java.util.concurrent.atomic.AtomicInteger();
        when(hierarchicalSummaryClient.summarizeRepository(anyString(), anyList())).thenAnswer(invocation ->
                new SummaryResult("repo summary v" + repoSummaryCounter.incrementAndGet(), "haiku-test", 30, 15));
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        String identifier = LocalPathSource.identifierFor(repoDir);
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getRepoSummaryText()).isEqualTo("repo summary v1");
        assertThat(moduleSummaryRepository.findByRepositoryId(repository.getId())).isNotEmpty();

        Files.delete(repoDir.resolve("Solo.java"));
        IndexingResult second = indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        assertThat(second.deleted()).isEqualTo(1);
        Repository afterAllDeleted = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(afterAllDeleted.getStatus()).isEqualTo(RepositoryStatus.READY); // not FAILED, just empty
        assertThat(moduleSummaryRepository.findByRepositoryId(afterAllDeleted.getId())).isEmpty();
        // The fix: repo_summary_* is cleared (null), not left describing a vanished module.
        assertThat(afterAllDeleted.getRepoSummaryText()).isNull();
        assertThat(afterAllDeleted.getRepoSummaryTokenCount()).isNull();
        assertThat(afterAllDeleted.getRepoSummaryModel()).isNull();
        assertThat(afterAllDeleted.getRepoSummaryGeneratedAt()).isNull();
        // Clearing is a pure DB write, not a Haiku call: still only the one repo-summary
        // call from the first index above.
        verify(hierarchicalSummaryClient, times(1)).summarizeRepository(anyString(), anyList());

        // Confirms the repo heals when a file is added back: the module (and hence the
        // repo) becomes "changed" again and gets a fresh summary.
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));
        Repository healedAgain = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(healedAgain.getRepoSummaryText()).isEqualTo("repo summary v2");
    }

    @Test
    void repositorySummaryFailureIsIsolatedAndDoesNotAbortTheRunOrLoseTheModuleSummaries(@TempDir Path repoDir)
            throws Exception {
        // The `catch (Exception repoSummaryFailure)` branch in
        // runHierarchicalSummaryPass was never exercised by any existing test --
        // moduleSummaryFailureIsIsolatedAndDoesNotAbortTheRun only fails the MODULE
        // call, never the REPO call. A Haiku failure at the top of the hierarchy must
        // not roll back or invalidate the module summaries that were already
        // successfully written in the same pass.
        stubSummaries();
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        when(hierarchicalSummaryClient.summarizeRepository(anyString(), anyList()))
                .thenThrow(new RuntimeException("simulated Haiku failure at repo level"));
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY); // not FAILED
        assertThat(repository.getRepoSummaryText()).isNull(); // never successfully written
        // The module summary pass ran to completion before the repo-level failure and
        // must not have been rolled back by it (they are separate @Transactional calls).
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), ""))
                .isPresent();
        // Regression guard: a RuntimeException with no usage must leave zero
        // REPO_SUMMARY_FAILED rows (design §③-2's "usage or nothing" rule).
        assertThat(llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "REPO_SUMMARY_FAILED".equals(l.getPurpose())))
                .isEmpty();
    }

    @Test
    void repositorySummaryFailureWithUsageIsRecordedAsAFailedRepoSummaryCall(@TempDir Path repoDir)
            throws Exception {
        // design doc indexing-failure-cost-accounting.md §②E: a repo-summary call that
        // returned a response but with unusable content still consumed billed tokens.
        stubSummaries();
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        when(hierarchicalSummaryClient.summarizeRepository(anyString(), anyList()))
                .thenThrow(new com.codelearn.llm.LlmUpstreamException(
                        "no usable text content", "REPO_SUMMARY_FAILED", "haiku-test", 30, 0));
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(repository.getRepoSummaryText()).isNull();
        // Isolation: the module summary written earlier in the same pass (module "" for
        // Solo.java at repo root) must not be rolled back by the later repo-summary failure
        // -- separate @Transactional writes (qa-tester audit item "격리 엣지").
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), ""))
                .isPresent();

        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "REPO_SUMMARY_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).hasSize(1);
        assertThat(failedLogs.get(0).getInputTokens()).isEqualTo(30);
        assertThat(failedLogs.get(0).getOutputTokens()).isEqualTo(0);
    }

    @Test
    void repositorySummaryBlankSummaryIsRecordedAsAFailedRepoSummaryCallAndSkipsFeatureExtraction(
            @TempDir Path repoDir) throws Exception {
        // backlog "모듈/레포 요약 공백 미검증" item (indexing-failure-cost-accounting.md §③-4):
        // mirrors repositorySummaryFailureWithUsageIsRecordedAsAFailedRepoSummaryCall, but the
        // client call itself succeeds (no throw) and merely returns a blank summaryText --
        // IndexingService's own guard must catch this before writeRepositorySummary AND before
        // extractAndWriteFeatures runs on a summary that was never actually persisted.
        stubSummaries();
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        when(hierarchicalSummaryClient.summarizeRepository(anyString(), anyList()))
                .thenReturn(new SummaryResult("", "haiku-test", 30, 0));
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY); // not FAILED
        assertThat(repository.getRepoSummaryText()).isNull(); // never successfully written
        // Isolation: the module summary written earlier in the same pass must survive.
        assertThat(moduleSummaryRepository.findByRepositoryIdAndModulePath(repository.getId(), ""))
                .isPresent();
        // Design intent (design doc addendum item 4): a blank repo summary must never reach
        // feature extraction -- there would be nothing meaningful to extract features from.
        verifyNoInteractions(featureExtractionClient);

        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "REPO_SUMMARY_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).hasSize(1);
        assertThat(failedLogs.get(0).getInputTokens()).isEqualTo(30);
        assertThat(failedLogs.get(0).getOutputTokens()).isEqualTo(0);
    }

    @Test
    void repositorySummaryBlankOnReindexLeavesThePreviouslyStoredRepoSummaryUnchanged(@TempDir Path repoDir)
            throws Exception {
        // Same "must not clobber an existing summary" guarantee as
        // moduleSummaryBlankOnReindexLeavesThePreviouslyStoredModuleSummaryUnchanged, one
        // level up the hierarchy.
        stubSummaries();
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        when(hierarchicalSummaryClient.summarizeRepository(anyString(), anyList()))
                .thenReturn(new SummaryResult("repo summary v1", "haiku-test", 30, 15));
        String identifier = LocalPathSource.identifierFor(repoDir);
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));
        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getRepoSummaryText()).isEqualTo("repo summary v1");

        // Change the file so the (only) module is "changed" again, forcing repo regeneration.
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo { int x; }\n");
        when(hierarchicalSummaryClient.summarizeRepository(anyString(), anyList()))
                .thenReturn(new SummaryResult(null, "haiku-test", 35, 0));

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository afterBlankReindex = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(afterBlankReindex.getRepoSummaryText()).isEqualTo("repo summary v1"); // not overwritten
        verify(featureExtractionClient, times(1)).extractFeatures(anyString(), anyString(), anyList()); // only the v1 run

        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "REPO_SUMMARY_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).hasSize(1);
        assertThat(failedLogs.get(0).getInputTokens()).isEqualTo(35);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "   ", "\n\t"})
    void repositorySummaryEveryBlankVariantIsTreatedAsAFailedRepoSummaryCall(String blankText, @TempDir Path repoDir)
            throws Exception {
        // qa-tester audit item (a), repo-level counterpart to
        // moduleSummaryEveryBlankVariantIsTreatedAsAFailedModuleSummaryCall: the existing
        // agent-a tests only exercised "" and null across two different tests for this
        // branch, never whitespace-only, and never all three against the same guard.
        stubSummaries();
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        when(hierarchicalSummaryClient.summarizeRepository(anyString(), anyList()))
                .thenReturn(new SummaryResult(blankText, "haiku-test", 30, 0));
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(repository.getRepoSummaryText()).isNull();
        verifyNoInteractions(featureExtractionClient);
        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "REPO_SUMMARY_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).hasSize(1);
        assertThat(failedLogs.get(0).getInputTokens()).isEqualTo(30);
    }

    @Test
    void repositorySummaryBlankWithoutAModelDoesNotRecordAFailedCallLog(@TempDir Path repoDir) throws Exception {
        // qa-tester audit item (b), repo-level counterpart to
        // moduleSummaryBlankWithoutAModelDoesNotRecordAFailedCallLog: a test-double client
        // handing back SummaryResult(blank, null, null, null) directly must not crash and
        // must not fabricate a REPO_SUMMARY_FAILED row with a null model.
        stubSummaries();
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        when(hierarchicalSummaryClient.summarizeRepository(anyString(), anyList()))
                .thenReturn(new SummaryResult(null, null, null, null));
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(repository.getRepoSummaryText()).isNull();
        verifyNoInteractions(featureExtractionClient);
        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "REPO_SUMMARY_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).isEmpty();
    }

    // --- Week 6 tests added by agent-a-coder (feature extraction, design doc
    // week6-feature-sections.md §⑥.3) ---

    @Test
    void firstIndexPersistsExtractedFeaturesInDisplayOrder(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        when(featureExtractionClient.extractFeatures(anyString(), anyString(), anyList()))
                .thenReturn(new FeatureExtractionResult(
                        List.of(new ExtractedFeature("Calculator Logic", "Arithmetic operations"),
                                new ExtractedFeature("Utility Helpers", "Shared helper functions")),
                        "haiku-test", 40, 15));
        copySampleRepo(repoDir);
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        List<RepoFeature> features = repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId());
        assertThat(features).extracting(RepoFeature::getLabel)
                .containsExactly("Calculator Logic", "Utility Helpers");
        assertThat(features).extracting(RepoFeature::getDisplayOrder).containsExactly(0, 1);
    }

    @Test
    void changedFileRegeneratesRepoSummaryAndReplacesFeaturesWithTheNewSet(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        java.util.concurrent.atomic.AtomicInteger callCount = new java.util.concurrent.atomic.AtomicInteger();
        when(featureExtractionClient.extractFeatures(anyString(), anyString(), anyList())).thenAnswer(invocation -> {
            int call = callCount.incrementAndGet();
            return new FeatureExtractionResult(
                    List.of(new ExtractedFeature("Feature v" + call, "desc v" + call)), "haiku-test", 10, 5);
        });
        copySampleRepo(repoDir);
        String identifier = LocalPathSource.identifierFor(repoDir);
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));
        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId()))
                .extracting(RepoFeature::getLabel).containsExactly("Feature v1");

        Files.writeString(repoDir.resolve("Calculator.java"),
                "package sample;\npublic class Calculator { public int multiply(int a, int b) { return a * b; } }\n");
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        verify(featureExtractionClient, times(2)).extractFeatures(anyString(), anyString(), anyList());
        List<RepoFeature> features = repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId());
        assertThat(features).extracting(RepoFeature::getLabel).containsExactly("Feature v2");
        assertThat(features).noneMatch(f -> f.getLabel().equals("Feature v1"));
    }

    @Test
    void featureExtractionIsNeverCalledWhenTheRepoSummaryCallItselfFails(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        when(hierarchicalSummaryClient.summarizeRepository(anyString(), anyList()))
                .thenThrow(new RuntimeException("simulated Haiku failure at repo level"));
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        verify(featureExtractionClient, times(0)).extractFeatures(anyString(), anyString(), anyList());
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId())).isEmpty();
    }

    @Test
    void deletingAllFilesAlsoClearsAnyPreviouslyExtractedFeatures(@TempDir Path repoDir) throws Exception {
        stubSummaries();
        when(featureExtractionClient.extractFeatures(anyString(), anyString(), anyList()))
                .thenReturn(new FeatureExtractionResult(
                        List.of(new ExtractedFeature("Solo Feature", "desc")), "haiku-test", 10, 5));
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        String identifier = LocalPathSource.identifierFor(repoDir);
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));
        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId())).isNotEmpty();

        Files.delete(repoDir.resolve("Solo.java"));
        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId())).isEmpty();
        // Week 6 critical-fix: the marker tracked "attempted for the now-gone summary" and
        // must reset too, otherwise a later reindex that regains a summary would still look
        // "already attempted" to RepoFeatureService's lazy path even though no extraction ran
        // for the new summary.
        Repository afterClear = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(afterClear.getFeaturesExtractedAt()).isNull();
    }

    @Test
    void featureExtractionFailureIsIsolatedAndDoesNotAffectRepositoryStatusOrTheRepoSummary(
            @TempDir Path repoDir) throws Exception {
        stubSummaries();
        when(featureExtractionClient.extractFeatures(anyString(), anyString(), anyList()))
                .thenThrow(new RuntimeException("simulated feature extraction failure"));
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(repository.getRepoSummaryText()).isNotNull(); // untouched by the feature-extraction failure
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId())).isEmpty();
        // Week 6 critical-fix: extractFeatures() itself threw -- logFeatureExtractionCall (and
        // therefore the features_extracted_at marker write) is never reached, so a later
        // RepoFeatureService.getSections() lazy backfill for this repo is still allowed to
        // retry rather than being permanently locked out by a hard/transient failure.
        assertThat(repository.getFeaturesExtractedAt()).isNull();
        // Regression guard: a RuntimeException with no usage must leave zero
        // FEATURE_EXTRACTION_FAILED rows (design §③-2's "usage or nothing" rule).
        assertThat(llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "FEATURE_EXTRACTION_FAILED".equals(l.getPurpose())))
                .isEmpty();
    }

    @Test
    void featureExtractionFailureWithUsageIsRecordedAsAFailedFeatureExtractionCall(@TempDir Path repoDir)
            throws Exception {
        // design doc indexing-failure-cost-accounting.md §②E: a feature-extraction call that
        // returned a response but with unusable content still consumed billed tokens; the
        // repo summary/module summaries written earlier in the same pass must not roll back
        // (design week6-feature-sections.md §②E's existing guarantee, reconfirmed here).
        stubSummaries();
        when(featureExtractionClient.extractFeatures(anyString(), anyString(), anyList()))
                .thenThrow(new com.codelearn.llm.LlmUpstreamException(
                        "no content", "FEATURE_EXTRACTION_FAILED", "haiku-test", 40, 0));
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(repository.getRepoSummaryText()).isNotNull(); // untouched by the feature-extraction failure
        assertThat(repository.getFeaturesExtractedAt()).isNull(); // retry still allowed

        List<LlmCallLog> failedLogs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .filter(l -> "FEATURE_EXTRACTION_FAILED".equals(l.getPurpose()))
                .toList();
        assertThat(failedLogs).hasSize(1);
        assertThat(failedLogs.get(0).getInputTokens()).isEqualTo(40);
        assertThat(failedLogs.get(0).getOutputTokens()).isEqualTo(0);
    }

    @Test
    void emptyOrUnparsedFeatureExtractionResultLeavesRepoFeatureUntouchedButStillSucceeds(
            @TempDir Path repoDir) throws Exception {
        // Default stubExternalCalls() already returns an empty feature list -- this test
        // pins that the run still reaches READY and simply leaves repo_feature empty,
        // rather than treating "zero features parsed" as any kind of failure.
        stubSummaries();
        Files.writeString(repoDir.resolve("Solo.java"), "public class Solo {}\n");
        String identifier = LocalPathSource.identifierFor(repoDir);

        indexingService.indexRepository(identifier, new LocalPathSource(repoDir));

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(repoFeatureRepository.findByRepositoryIdOrderByDisplayOrder(repository.getId())).isEmpty();
        // Week 6 critical-fix: extractFeatures() DID return successfully here (just with zero
        // features) -- the marker must be set so a later lazy backfill for this repo does not
        // re-pay for the same "nothing to extract" answer on every GET.
        assertThat(repository.getFeaturesExtractedAt()).isNotNull();
    }

    private static void runGit(Path workingDir, String... args) throws IOException, InterruptedException {
        String[] command = new String[args.length + 1];
        command[0] = "git";
        System.arraycopy(args, 0, command, 1, args.length);
        Process process = new ProcessBuilder(command)
                .directory(workingDir.toFile())
                .redirectErrorStream(true)
                .start();
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            String output = new String(process.getInputStream().readAllBytes());
            throw new IllegalStateException("git command failed: " + String.join(" ", command) + "\n" + output);
        }
    }

    private static String argThatNotEquals(String excluded) {
        return org.mockito.ArgumentMatchers.argThat(path -> !excluded.equals(path));
    }

    private void stubSummaries() {
        when(summarizationClient.summarizeFile(anyString(), any(), anyString()))
                .thenReturn(new SummaryResult("a short summary", "haiku-test", 42, 12));
    }

    private void copySampleRepo(Path target) throws IOException, URISyntaxException {
        URL resource = getClass().getClassLoader().getResource("sample-repo");
        Path source = Paths.get(resource.toURI());
        try (Stream<Path> walk = Files.walk(source)) {
            walk.forEach(p -> {
                try {
                    Path relative = source.relativize(p);
                    if (relative.toString().isEmpty()) {
                        return;
                    }
                    Path destination = target.resolve(relative.toString());
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(destination);
                    } else {
                        Files.createDirectories(destination.getParent());
                        Files.copy(p, destination, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }
}
