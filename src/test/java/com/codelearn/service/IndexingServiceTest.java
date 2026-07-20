package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.CodeChunk;
import com.codelearn.domain.FileSummary;
import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.domain.SourceFile;
import com.codelearn.indexing.GitCloneSource;
import com.codelearn.indexing.LocalPathSource;
import com.codelearn.indexing.RepositorySource;
import com.codelearn.llm.SummarizationClient;
import com.codelearn.llm.SummaryResult;
import com.codelearn.repository.CodeChunkRepository;
import com.codelearn.repository.FileSummaryRepository;
import com.codelearn.repository.LlmCallLogRepository;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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

    @MockBean
    private SummarizationClient summarizationClient;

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
        assertThat(llmCallLogRepository.findAll().stream()
                .filter(log -> log.getRepository() != null && log.getRepository().getId().equals(repository.getId()))
                .count()).isEqualTo(SAMPLE_REPO_FILE_COUNT);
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
    }

    @Test
    void pipelineLevelFailureMarksRepositoryFailed() {
        RepositorySource failingSource = new RepositorySource() {
            @Override
            public Path resolveLocalDirectory() throws IOException {
                throw new IOException("boom");
            }
        };
        String identifier = "local:does-not-matter-" + System.nanoTime();

        assertThatThrownBy(() -> indexingService.indexRepository(identifier, failingSource))
                .isInstanceOf(IndexingException.class);

        Repository repository = repositoryRepository.findByIdentifier(identifier).orElseThrow();
        assertThat(repository.getStatus()).isEqualTo(RepositoryStatus.FAILED);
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
                .toList();
        assertThat(logs).hasSize(1);
        LlmCallLog logEntry = logs.get(0);
        assertThat(logEntry.getModel()).isEqualTo("haiku-test-model");
        assertThat(logEntry.getInputTokens()).isEqualTo(777);
        assertThat(logEntry.getOutputTokens()).isEqualTo(88);
        assertThat(logEntry.getEstimatedCost()).isNull(); // deferred to W4 by design
        assertThat(logEntry.getPurpose()).isEqualTo("FILE_SUMMARY");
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
