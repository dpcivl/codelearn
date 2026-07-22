package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.repository.CodeChunkRepository;
import com.codelearn.repository.FileSummaryRepository;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.repository.SourceFileRepository;
import com.codelearn.web.dto.IndexingProgressResponse;
import java.time.OffsetDateTime;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Pure Mockito unit tests (design doc week6-indexing-status.md §⑥.4) — the phase
 * heuristic's five branches, each isolated from the real query implementations (those
 * are Testcontainers-tested separately, see the *RepositoryTest classes).
 */
class IndexingProgressServiceTest {

    private static final Long REPO_ID = 42L;

    private RepositoryRepository repositoryRepository;
    private SourceFileRepository sourceFileRepository;
    private FileSummaryRepository fileSummaryRepository;
    private CodeChunkRepository codeChunkRepository;
    private LlmCallLogRepository llmCallLogRepository;
    private IndexingProgressService service;

    @BeforeEach
    void setUp() {
        repositoryRepository = mock(RepositoryRepository.class);
        sourceFileRepository = mock(SourceFileRepository.class);
        fileSummaryRepository = mock(FileSummaryRepository.class);
        codeChunkRepository = mock(CodeChunkRepository.class);
        llmCallLogRepository = mock(LlmCallLogRepository.class);
        service = new IndexingProgressService(
                repositoryRepository, sourceFileRepository, fileSummaryRepository,
                codeChunkRepository, llmCallLogRepository);
    }

    @Test
    void throwsRepositoryNotFoundWhenTheIdDoesNotExist() {
        when(repositoryRepository.findById(REPO_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.buildProgress(REPO_ID))
                .isInstanceOf(RepositoryNotFoundException.class);
    }

    @Test
    void phaseIsCollectingWhenNoFilesHaveBeenWrittenYet() {
        stubRepository(RepositoryStatus.INDEXING);
        stubCounts(0, 0, 0, 0);

        IndexingProgressResponse result = service.buildProgress(REPO_ID);

        assertThat(result.phase()).isEqualTo("COLLECTING");
    }

    @Test
    void phaseIsSummarizingWhenFilesExistButNothingIsEmbeddedYet() {
        stubRepository(RepositoryStatus.INDEXING);
        stubCounts(10, 8, 0, 0);

        IndexingProgressResponse result = service.buildProgress(REPO_ID);

        assertThat(result.phase()).isEqualTo("SUMMARIZING");
    }

    @Test
    void phaseIsEmbeddingWhenSomeButNotAllChunksAreEmbedded() {
        stubRepository(RepositoryStatus.INDEXING);
        stubCounts(10, 10, 50, 20);

        IndexingProgressResponse result = service.buildProgress(REPO_ID);

        assertThat(result.phase()).isEqualTo("EMBEDDING");
    }

    @Test
    void phaseIsFinalizingWhenEveryChunkIsEmbedded() {
        stubRepository(RepositoryStatus.INDEXING);
        stubCounts(10, 10, 50, 50);

        IndexingProgressResponse result = service.buildProgress(REPO_ID);

        assertThat(result.phase()).isEqualTo("FINALIZING");
    }

    @Test
    void phaseIsNullWhenStatusIsNotIndexing() {
        stubRepository(RepositoryStatus.READY);
        stubCounts(10, 10, 50, 50);

        IndexingProgressResponse result = service.buildProgress(REPO_ID);

        assertThat(result.phase()).isNull();
        assertThat(result.status()).isEqualTo("READY");
    }

    // --- Gap-closing tests added by qa-tester (Week 6 audit): the null-phase branch was
    // only ever exercised for READY. FAILED is the other, arguably more important, case --
    // a failed run can leave the four counters sitting at ANY point mid-pipeline (a crash
    // can happen during SUMMARIZING/EMBEDDING/etc just as easily as at the very start), so
    // proving the heuristic is skipped there too (not just "READY happens to look done")
    // matters: applying it to a FAILED repository with partial counts would otherwise
    // mislabel a dead run as still "SUMMARIZING"/"EMBEDDING". PENDING (the other
    // non-INDEXING, still-pollable status per the frontend's `isPolling` gate) is checked
    // for the same reason -- before the pipeline has written anything yet. ---

    @Test
    void phaseIsNullWhenStatusIsFailedEvenWithPartialMidPipelineCounts() {
        stubRepository(RepositoryStatus.FAILED);
        // Counts frozen mid-EMBEDDING at the moment of the crash -- without the
        // status-gate, phaseFor(...) alone would say "EMBEDDING", which is wrong: the run
        // is dead, not in progress.
        stubCounts(10, 10, 50, 20);

        IndexingProgressResponse result = service.buildProgress(REPO_ID);

        assertThat(result.phase()).isNull();
        assertThat(result.status()).isEqualTo("FAILED");
    }

    @Test
    void phaseIsNullWhenStatusIsPending() {
        stubRepository(RepositoryStatus.PENDING);
        stubCounts(0, 0, 0, 0);

        IndexingProgressResponse result = service.buildProgress(REPO_ID);

        assertThat(result.phase()).isNull();
        assertThat(result.status()).isEqualTo("PENDING");
    }

    @Test
    void lastActivityAtIsNullWhenNoLlmCallHasBeenLoggedYet() {
        stubRepository(RepositoryStatus.INDEXING);
        stubCounts(0, 0, 0, 0);
        when(llmCallLogRepository.findMaxCreatedAtByRepositoryId(REPO_ID)).thenReturn(Optional.empty());

        IndexingProgressResponse result = service.buildProgress(REPO_ID);

        assertThat(result.lastActivityAt()).isNull();
    }

    @Test
    void responseCarriesTheRawCountsAndRepositoryIdThrough() {
        stubRepository(RepositoryStatus.INDEXING);
        stubCounts(3, 2, 7, 4);
        OffsetDateTime activity = OffsetDateTime.parse("2026-07-21T10:00:00Z");
        when(llmCallLogRepository.findMaxCreatedAtByRepositoryId(REPO_ID)).thenReturn(Optional.of(activity));

        IndexingProgressResponse result = service.buildProgress(REPO_ID);

        assertThat(result.repositoryId()).isEqualTo(REPO_ID);
        assertThat(result.filesCollected()).isEqualTo(3);
        assertThat(result.filesSummarized()).isEqualTo(2);
        assertThat(result.chunksTotal()).isEqualTo(7);
        assertThat(result.chunksEmbedded()).isEqualTo(4);
        assertThat(result.lastActivityAt()).isEqualTo(activity);
    }

    // --- Indexing UX slice (design doc indexing-ux-elapsed.md §②B) ---

    @Test
    void responseCarriesIndexingStartedAtThroughWhenPresent() {
        stubRepository(RepositoryStatus.INDEXING, OffsetDateTime.parse("2026-07-21T09:55:00Z"));
        stubCounts(3, 2, 7, 4);

        IndexingProgressResponse result = service.buildProgress(REPO_ID);

        assertThat(result.indexingStartedAt()).isEqualTo(OffsetDateTime.parse("2026-07-21T09:55:00Z"));
    }

    @Test
    void indexingStartedAtIsNullWhenTheRepositoryHasNeverBeenReservedSinceTheMigration() {
        stubRepository(RepositoryStatus.INDEXING, null);
        stubCounts(3, 2, 7, 4);

        IndexingProgressResponse result = service.buildProgress(REPO_ID);

        assertThat(result.indexingStartedAt()).isNull();
    }

    private void stubRepository(RepositoryStatus status) {
        stubRepository(status, null);
    }

    private void stubRepository(RepositoryStatus status, OffsetDateTime indexingStartedAt) {
        Repository repository = new Repository("owner/repo", status);
        ReflectionTestUtils.setField(repository, "id", REPO_ID);
        repository.setIndexingStartedAt(indexingStartedAt);
        when(repositoryRepository.findById(REPO_ID)).thenReturn(Optional.of(repository));
    }

    private void stubCounts(long filesCollected, long filesSummarized, long chunksTotal, long chunksEmbedded) {
        when(sourceFileRepository.countByRepositoryId(REPO_ID)).thenReturn(filesCollected);
        when(fileSummaryRepository.countByRepositoryId(eq(REPO_ID))).thenReturn(filesSummarized);
        when(codeChunkRepository.countByRepositoryId(eq(REPO_ID))).thenReturn(chunksTotal);
        when(codeChunkRepository.countEmbeddedByRepositoryId(eq(REPO_ID))).thenReturn(chunksEmbedded);
        when(llmCallLogRepository.findMaxCreatedAtByRepositoryId(REPO_ID)).thenReturn(Optional.empty());
    }
}
