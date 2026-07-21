package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.llm.LlmCostCalculator;
import com.codelearn.llm.LlmUpstreamException;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.repository.SourceFileRepository;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Real-Postgres test of {@link FileIndexWriter}'s Week 6 addition (design doc
 * indexing-failure-cost-accounting.md §⑥) -- no test file existed for this class before this
 * slice (its Week 2/3 methods were only ever exercised indirectly via {@code
 * IndexingServiceTest}); the new method is narrow enough to warrant direct coverage here.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class FileIndexWriterTest {

    @Autowired
    private FileIndexWriter writer;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private SourceFileRepository sourceFileRepository;

    @Autowired
    private LlmCallLogRepository llmCallLogRepository;

    @Autowired
    private LlmCostCalculator llmCostCalculator;

    @Test
    void writeFailedFileSummaryWritesALlmCallLogRowWithTheExceptionsModelTokensAndPurpose() {
        Repository repository = newRepository("failed-file");
        LlmUpstreamException failure = new LlmUpstreamException(
                "no usable text content", "FILE_SUMMARY_FAILED", "haiku-test", 42, 7);

        writer.writeFailedFileSummary(repository, failure);

        List<LlmCallLog> logs = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .toList();
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getPurpose()).isEqualTo("FILE_SUMMARY_FAILED");
        assertThat(logs.get(0).getModel()).isEqualTo("haiku-test");
        assertThat(logs.get(0).getInputTokens()).isEqualTo(42);
        assertThat(logs.get(0).getOutputTokens()).isEqualTo(7);
    }

    @Test
    void writeFailedFileSummaryWritesNoSourceFileRow() {
        // Unlike writeFileResult, this method must not persist any SourceFile/FileSummary/
        // CodeChunk row -- only the llm_call_log accounting (design §②E).
        Repository repository = newRepository("failed-file-no-source");
        LlmUpstreamException failure = new LlmUpstreamException(
                "no content", "FILE_SUMMARY_FAILED", "haiku-test", 10, 0);

        writer.writeFailedFileSummary(repository, failure);

        assertThat(sourceFileRepository.findByRepositoryId(repository.getId())).isEmpty();
    }

    @Test
    void writeFailedFileSummaryComputesEstimatedCostViaLlmCostCalculatorLikeTheSuccessPathDoes() {
        Repository repository = newRepository("failed-file-cost");
        LlmUpstreamException failure = new LlmUpstreamException(
                "no content", "FILE_SUMMARY_FAILED", "claude-haiku-4-5-20251001", 1000, 200);

        writer.writeFailedFileSummary(repository, failure);

        LlmCallLog logEntry = llmCallLogRepository.findAll().stream()
                .filter(l -> l.getRepository() != null && l.getRepository().getId().equals(repository.getId()))
                .findFirst().orElseThrow();
        assertThat(logEntry.getEstimatedCost())
                .isNotNull()
                .isEqualTo(llmCostCalculator.estimate("claude-haiku-4-5-20251001", 1000, 200));
    }

    private Repository newRepository(String identifierSuffix) {
        return repositoryRepository.save(
                new Repository("local:fiw-test-" + identifierSuffix + "-" + System.nanoTime(),
                        RepositoryStatus.READY));
    }
}
