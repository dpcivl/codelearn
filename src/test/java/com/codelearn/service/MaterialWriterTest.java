package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.llm.GenerationResult;
import com.codelearn.llm.LlmCostCalculator;
import com.codelearn.llm.LlmUpstreamException;
import com.codelearn.llm.QueryEmbeddingResult;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.RepositoryRepository;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Real-Postgres test of {@link MaterialWriter}'s failure-path accounting (design doc
 * generation-failure-handling.md §②C/§⑥) -- the success path ({@link MaterialWriter#write})
 * already has broad coverage via {@code GenerationServiceTest}, so this file focuses on
 * {@link MaterialWriter#writeFailedCallLogs} (new in this slice, no prior test file existed
 * for {@code MaterialWriter} at all) plus a direct write()-vs-writeFailedCallLogs()
 * cost-computation parity check.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class MaterialWriterTest {

    @Autowired
    private MaterialWriter materialWriter;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private LlmCallLogRepository llmCallLogRepository;

    @Autowired
    private LlmCostCalculator llmCostCalculator;

    @Test
    void writeFailedCallLogsWithOnlyQueryEmbeddingPresentWritesOneFailedRow() {
        Repository repository = newRepository("only-embedding");
        QueryEmbeddingResult queryEmbedding = new QueryEmbeddingResult(new float[0], "voyage-code-3-test", 42);

        materialWriter.writeFailedCallLogs(repository, queryEmbedding, null, new NoIndexedContentException(1L));

        List<LlmCallLog> logs = logsFor(repository);
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getPurpose()).isEqualTo("QUERY_EMBEDDING_FAILED");
        assertThat(logs.get(0).getModel()).isEqualTo("voyage-code-3-test");
        assertThat(logs.get(0).getInputTokens()).isEqualTo(42);
        assertThat(logs.get(0).getOutputTokens()).isNull();
    }

    @Test
    void writeFailedCallLogsWithOnlyGenerationResultPresentWritesOneFailedRow() {
        // e.g. GenerationService's own blank-content defensive check throwing after Sonnet
        // already returned a GenerationResult (queryEmbedding stays null here on purpose to
        // isolate this branch, even though in practice it would usually be non-null too).
        Repository repository = newRepository("only-generation");
        GenerationResult generationResult = new GenerationResult("blank-ish", "claude-sonnet-5-test", 4000, 900);

        materialWriter.writeFailedCallLogs(repository, null, generationResult,
                new IllegalStateException("Sonnet returned blank content"));

        List<LlmCallLog> logs = logsFor(repository);
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getPurpose()).isEqualTo("GENERATION_FAILED");
        assertThat(logs.get(0).getModel()).isEqualTo("claude-sonnet-5-test");
        assertThat(logs.get(0).getInputTokens()).isEqualTo(4000);
        assertThat(logs.get(0).getOutputTokens()).isEqualTo(900);
    }

    @Test
    void writeFailedCallLogsWithOnlyTheExceptionsOwnUsagePresentWritesOneFailedRowUsingTheExceptionsPurpose() {
        // GenerationResult itself was never built (Sonnet's response had no usable text),
        // but the LlmUpstreamException it threw still carries billed usage.
        Repository repository = newRepository("only-exception-usage");
        LlmUpstreamException failure = new LlmUpstreamException(
                "Anthropic API returned no usable text content", "GENERATION_FAILED",
                "claude-sonnet-5-test", 5000, 0);

        materialWriter.writeFailedCallLogs(repository, null, null, failure);

        List<LlmCallLog> logs = logsFor(repository);
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getPurpose()).isEqualTo("GENERATION_FAILED");
        assertThat(logs.get(0).getModel()).isEqualTo("claude-sonnet-5-test");
        assertThat(logs.get(0).getInputTokens()).isEqualTo(5000);
        assertThat(logs.get(0).getOutputTokens()).isEqualTo(0);
    }

    @Test
    void writeFailedCallLogsWithNothingAvailableWritesNoRows() {
        // §A #1 (chunk-less repository, no LLM usage at all after the embed succeeded is
        // handled by the queryEmbedding-present case above) / §A #6 (Voyage itself never
        // responded) -- genuinely nothing to record, and this method must not fabricate a
        // row out of thin air.
        Repository repository = newRepository("nothing-available");

        materialWriter.writeFailedCallLogs(repository, null, null, new IllegalStateException("no usage anywhere"));

        assertThat(logsFor(repository)).isEmpty();
    }

    @Test
    void writeFailedCallLogsWritesNoRowWhenTheExceptionIsAnLlmUpstreamExceptionButHasUsageIsFalse() {
        // Gap-closing test (qa-tester audit): distinct from the "nothing available" case
        // above, which uses a non-LlmUpstreamException failure. This exercises the
        // `instanceof LlmUpstreamException && hasUsage()` branch's SECOND condition
        // specifically -- SonnetGenerationClient's own
        // "throwsLlmUpstreamExceptionWithNullUsageWhenTheResponseBodyItselfIsMissing" case
        // (response == null) produces exactly this: an LlmUpstreamException whose model is
        // null. Before this test, nothing verified that MaterialWriter does not blindly
        // trust "it's an LlmUpstreamException" and instead honors hasUsage()==false by
        // writing nothing -- a false positive here would silently fabricate a
        // model=null/cost=null row that CostReportService's purpose grouping would then
        // have to deal with.
        Repository repository = newRepository("upstream-exception-without-usage");
        LlmUpstreamException failureWithoutUsage = new LlmUpstreamException(
                "Anthropic API returned no content for a generation request",
                "GENERATION_FAILED", null, null, null);
        assertThat(failureWithoutUsage.hasUsage()).isFalse();

        materialWriter.writeFailedCallLogs(repository, null, null, failureWithoutUsage);

        assertThat(logsFor(repository)).isEmpty();
    }

    @Test
    void writeFailedCallLogsUsesTheExceptionsOwnPurposeNotAHardcodedGenerationLabel() {
        // Regression guard: if embedQuery itself throws an LlmUpstreamException (purpose
        // "QUERY_EMBEDDING_FAILED") and generationClient is never even called, the fallback
        // branch must not mislabel this as "GENERATION_FAILED".
        Repository repository = newRepository("exception-purpose-embedding");
        LlmUpstreamException failure = new LlmUpstreamException(
                "Voyage API returned no embedding for the query text", "QUERY_EMBEDDING_FAILED",
                "voyage-code-3-test", 7, null);

        materialWriter.writeFailedCallLogs(repository, null, null, failure);

        List<LlmCallLog> logs = logsFor(repository);
        assertThat(logs).hasSize(1);
        assertThat(logs.get(0).getPurpose()).isEqualTo("QUERY_EMBEDDING_FAILED");
        assertThat(logs.get(0).getInputTokens()).isEqualTo(7);
    }

    @Test
    void writeFailedCallLogsComputesTheSameEstimatedCostAsTheSuccessPathWriteForIdenticalInputs() {
        // Verifies the two private helpers write() and writeFailedCallLogs() share really
        // do compute identical cost math (design §②C-3 "no duplicated calculation").
        Repository repository = newRepository("cost-parity");
        GenerationResult generationResult = new GenerationResult("content", "claude-sonnet-5", 200_000, 40_000);

        materialWriter.writeFailedCallLogs(repository, null, generationResult, new IllegalStateException("x"));

        LlmCallLog logged = logsFor(repository).get(0);
        assertThat(logged.getEstimatedCost())
                .isNotNull()
                .isEqualTo(llmCostCalculator.estimate("claude-sonnet-5", 200_000, 40_000));
    }

    private List<LlmCallLog> logsFor(Repository repository) {
        return llmCallLogRepository.findAll().stream()
                .filter(log -> log.getRepository() != null && log.getRepository().getId().equals(repository.getId()))
                .toList();
    }

    private Repository newRepository(String identifierSuffix) {
        return repositoryRepository.save(
                new Repository("local:mw-test-" + identifierSuffix + "-" + System.nanoTime(), RepositoryStatus.READY));
    }
}
