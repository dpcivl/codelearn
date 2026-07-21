package com.codelearn.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.FileSummary;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.domain.SourceFile;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * {@link FileSummaryRepository#countByRepositoryId} — the Week 6 progress endpoint's
 * {@code filesSummarized} counter (design doc week6-indexing-status.md §⑥.3). Exercises
 * the join through {@code sourceFile.repository.id} against real Postgres (no direct
 * {@code repository_id} column on {@code file_summary} itself, so this cannot be a
 * derived Spring Data method).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class FileSummaryRepositoryTest {

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private SourceFileRepository sourceFileRepository;

    @Autowired
    private FileSummaryRepository fileSummaryRepository;

    @Test
    void countByRepositoryIdCountsOnlySummariesJoinedThroughThatRepositorysFiles() {
        Repository repositoryA = newRepository("count-a");
        Repository repositoryB = newRepository("count-b");
        SourceFile fileA1 = newSourceFile(repositoryA, "A1.java");
        SourceFile fileA2 = newSourceFile(repositoryA, "A2.java");
        SourceFile fileB1 = newSourceFile(repositoryB, "B1.java");
        fileSummaryRepository.save(new FileSummary(fileA1, "summary a1", 10, "haiku-test"));
        fileSummaryRepository.save(new FileSummary(fileA2, "summary a2", 10, "haiku-test"));
        fileSummaryRepository.save(new FileSummary(fileB1, "summary b1", 10, "haiku-test"));

        assertThat(fileSummaryRepository.countByRepositoryId(repositoryA.getId())).isEqualTo(2);
        assertThat(fileSummaryRepository.countByRepositoryId(repositoryB.getId())).isEqualTo(1);
    }

    @Test
    void countByRepositoryIdReturnsZeroForARepositoryWithNoSummariesYet() {
        Repository repository = newRepository("count-empty");
        // A source_file with no file_summary row yet (mid-processing state) must not be
        // counted -- this is the exact "partial progress" shape the Week 6 progress
        // endpoint needs to distinguish.
        newSourceFile(repository, "Unsummarized.java");

        assertThat(fileSummaryRepository.countByRepositoryId(repository.getId())).isZero();
    }

    private Repository newRepository(String identifierSuffix) {
        return repositoryRepository.save(
                new Repository("local:file-summary-repo-test-" + identifierSuffix + "-" + System.nanoTime(),
                        RepositoryStatus.READY));
    }

    private SourceFile newSourceFile(Repository repository, String path) {
        return sourceFileRepository.save(new SourceFile(repository, path, "0".repeat(64), "java"));
    }
}
