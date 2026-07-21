package com.codelearn.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.domain.SourceFile;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * {@link SourceFileRepository#countByRepositoryId} — the Week 6 progress endpoint's
 * {@code filesCollected} counter (design doc week6-indexing-status.md §⑥.3). No prior
 * test file existed for this repository; the existing {@code findByRepositoryId}/
 * {@code findByRepositoryIdAndPath} methods are already exercised indirectly through
 * {@code IndexingServiceTest}, so only the new derived-count method is covered here.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class SourceFileRepositoryTest {

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private SourceFileRepository sourceFileRepository;

    @Test
    void countByRepositoryIdCountsOnlyThatRepositorysFiles() {
        Repository repositoryA = newRepository("count-a");
        Repository repositoryB = newRepository("count-b");
        sourceFileRepository.save(new SourceFile(repositoryA, "A1.java", "0".repeat(64), "java"));
        sourceFileRepository.save(new SourceFile(repositoryA, "A2.java", "1".repeat(64), "java"));
        sourceFileRepository.save(new SourceFile(repositoryB, "B1.java", "2".repeat(64), "java"));

        assertThat(sourceFileRepository.countByRepositoryId(repositoryA.getId())).isEqualTo(2);
        assertThat(sourceFileRepository.countByRepositoryId(repositoryB.getId())).isEqualTo(1);
    }

    @Test
    void countByRepositoryIdReturnsZeroForARepositoryWithNoFiles() {
        Repository repository = newRepository("count-empty");

        assertThat(sourceFileRepository.countByRepositoryId(repository.getId())).isZero();
    }

    private Repository newRepository(String identifierSuffix) {
        return repositoryRepository.save(
                new Repository("local:source-file-repo-test-" + identifierSuffix + "-" + System.nanoTime(),
                        RepositoryStatus.READY));
    }
}
