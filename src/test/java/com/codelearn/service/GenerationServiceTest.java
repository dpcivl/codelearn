package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.CodeChunk;
import com.codelearn.domain.LearningMaterial;
import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.ModuleSummary;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.domain.SourceFile;
import com.codelearn.llm.GenerationClient;
import com.codelearn.llm.GenerationResult;
import com.codelearn.llm.LlmCostCalculator;
import com.codelearn.llm.QueryEmbeddingResult;
import com.codelearn.llm.VoyageEmbeddingClient;
import com.codelearn.repository.CodeChunkRepository;
import com.codelearn.repository.LearningMaterialRepository;
import com.codelearn.repository.LlmCallLogRepository;
import com.codelearn.repository.ModuleSummaryRepository;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.repository.SourceFileRepository;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

/**
 * End-to-end generation-flow test against a real Postgres (Testcontainers), with the two
 * LLM call sites (Voyage query embedding, Sonnet generation) mocked via @MockBean — zero
 * real network calls, zero tokens spent (design doc week4-generation-async.md §2.g).
 * top-k is pinned to 2 via the property override below so retrieval width is
 * deterministic in the "not the whole repo" assertions.
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@TestPropertySource(properties = "codelearn.generation.top-k=2")
class GenerationServiceTest {

    @Autowired
    private GenerationService generationService;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private SourceFileRepository sourceFileRepository;

    @Autowired
    private CodeChunkRepository codeChunkRepository;

    @Autowired
    private ModuleSummaryRepository moduleSummaryRepository;

    @Autowired
    private LlmCallLogRepository llmCallLogRepository;

    @Autowired
    private LlmCostCalculator llmCostCalculator;

    @Autowired
    private LearningMaterialRepository learningMaterialRepository;

    @MockBean
    private VoyageEmbeddingClient voyageEmbeddingClient;

    @MockBean
    private GenerationClient generationClient;

    @Test
    void generateAssemblesPromptFromRepoSummaryRelevantModuleSummariesAndTopKChunksOnlyNotTheWholeRepo() {
        Repository repository = readyRepositoryWithSummary("gen-flow", "Repo overall summary text.");

        SourceFile nearFile = sourceFileRepository.save(new SourceFile(repository, "moduleA/Near.java", "h1", "java"));
        SourceFile farFile = sourceFileRepository.save(new SourceFile(repository, "moduleB/Far.java", "h2", "java"));
        moduleSummaryRepository.save(new ModuleSummary(repository, "moduleA", "Module A summary text.", 10, "haiku-test"));
        moduleSummaryRepository.save(new ModuleSummary(repository, "moduleB", "Module B summary text.", 10, "haiku-test"));

        float[] query = axisVector(0, 1f);
        CodeChunk near1 = saveChunk(nearFile, "NEAR_CONTENT_1", axisVector(0, 1f));
        CodeChunk near2 = saveChunk(nearFile, "NEAR_CONTENT_2", axisVector(0, 1f, 1, 0.3f));
        saveChunk(farFile, "FAR_CONTENT_EXCLUDED", axisVector(1, 1f)); // topK=2 excludes this one

        when(voyageEmbeddingClient.embedQuery("How does X work"))
                .thenReturn(new QueryEmbeddingResult(query, "voyage-code-3-test", 5));
        when(generationClient.generate(anyString(), anyString(), anyString()))
                .thenReturn(new GenerationResult("Generated learning material.", "claude-sonnet-5-test", 4000, 800));

        LearningMaterial material = generationService.generate(repository.getId(), "How does X work", "explainer");

        ArgumentCaptor<String> cacheableContextCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> userMessageCaptor = ArgumentCaptor.forClass(String.class);
        verify(generationClient).generate(anyString(), cacheableContextCaptor.capture(), userMessageCaptor.capture());
        String cacheableContext = cacheableContextCaptor.getValue();
        String userMessage = userMessageCaptor.getValue();

        // The repo summary is the cacheable block (design §2.e, Week 4c) -- everything
        // else (module summaries, chunks, section/materialType) is the uncached block.
        assertThat(cacheableContext).contains("Repo overall summary text.");
        assertThat(userMessage)
                .doesNotContain("Repo overall summary text.")
                .contains("Module A summary text.")
                .contains("NEAR_CONTENT_1")
                .contains("NEAR_CONTENT_2")
                .contains("How does X work")
                .contains("explainer");
        // The core "not the whole repository" assertion (CLAUDE.md §4 invariant): the
        // unretrieved module's summary and the unretrieved chunk's content must be absent.
        assertThat(userMessage)
                .doesNotContain("Module B summary text.")
                .doesNotContain("FAR_CONTENT_EXCLUDED");

        assertThat(material.getId()).isNotNull();
        assertThat(material.getSourceChunkIds()).containsExactlyInAnyOrder(near1.getId(), near2.getId());
        assertThat(material.getContent()).isEqualTo("Generated learning material.");
        assertThat(material.getModel()).isEqualTo("claude-sonnet-5-test");
        assertThat(material.getSection()).isEqualTo("How does X work");
        assertThat(material.getMaterialType()).isEqualTo("explainer");
    }

    @Test
    void generateUsesTheQueryInputTypeEmbeddingNeverTheDocumentBatchOne() {
        Repository repository = readyRepositoryWithSummary("gen-embed-type", "summary");
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));
        saveChunk(file, "content", axisVector(0, 1f));

        when(voyageEmbeddingClient.embedQuery(anyString()))
                .thenReturn(new QueryEmbeddingResult(axisVector(0, 1f), "voyage-code-3-test", 3));
        when(generationClient.generate(anyString(), anyString(), anyString()))
                .thenReturn(new GenerationResult("content", "model", 1, 1));

        generationService.generate(repository.getId(), "topic", null);

        verify(voyageEmbeddingClient).embedQuery("topic");
        verify(voyageEmbeddingClient, never()).embed(anyList());
    }

    @Test
    void generateRecordsBothLlmCallLogRowsWithNullEstimatedCostForUnpricedTestModels() {
        Repository repository = readyRepositoryWithSummary("gen-calllog", "summary");
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));
        saveChunk(file, "content", axisVector(0, 1f));

        when(voyageEmbeddingClient.embedQuery(anyString()))
                .thenReturn(new QueryEmbeddingResult(axisVector(0, 1f), "voyage-code-3-test", 42));
        when(generationClient.generate(anyString(), anyString(), anyString()))
                .thenReturn(new GenerationResult("content", "claude-sonnet-5-test", 4000, 900));

        LearningMaterial material = generationService.generate(repository.getId(), "topic", "type");

        List<LlmCallLog> logs = llmCallLogRepository.findAll().stream()
                .filter(log -> log.getRepository() != null && log.getRepository().getId().equals(repository.getId()))
                .toList();
        assertThat(logs).hasSize(2);

        // "voyage-code-3-test"/"claude-sonnet-5-test" are fake test-only model strings,
        // not the real model ids configured under llm.pricing.models in application.yml
        // (e.g. "voyage-code-3"/"claude-sonnet-5") -- LlmCostCalculator's "unknown model"
        // path (never a fabricated number) is what produces null here, not an unwired
        // feature. See generateRecordsCorrectlyComputedEstimatedCostForAKnownPricedModel
        // below for the non-null/correct-value case.
        LlmCallLog embeddingLog = logs.stream().filter(l -> "QUERY_EMBEDDING".equals(l.getPurpose())).findFirst().orElseThrow();
        assertThat(embeddingLog.getModel()).isEqualTo("voyage-code-3-test");
        assertThat(embeddingLog.getInputTokens()).isEqualTo(42);
        assertThat(embeddingLog.getOutputTokens()).isNull();
        assertThat(embeddingLog.getEstimatedCost()).isNull();

        LlmCallLog generationLog = logs.stream().filter(l -> "GENERATION".equals(l.getPurpose())).findFirst().orElseThrow();
        assertThat(generationLog.getModel()).isEqualTo("claude-sonnet-5-test");
        assertThat(generationLog.getInputTokens()).isEqualTo(4000);
        assertThat(generationLog.getOutputTokens()).isEqualTo(900);
        assertThat(generationLog.getEstimatedCost()).isNull();

        assertThat(material.getId()).isNotNull();
    }

    @Test
    void generateRecordsCorrectlyComputedEstimatedCostForAKnownPricedModel() {
        // Uses the real default model ids (application.yml's anthropic.sonnet-model /
        // voyage.model defaults, which llm.pricing.models is keyed on) instead of the
        // other tests' fake "-test" suffixed strings, so LlmCostCalculator actually finds
        // a pricing entry and MaterialWriter persists a non-null estimated_cost (Week 4c).
        Repository repository = readyRepositoryWithSummary("gen-calllog-priced", "summary");
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));
        saveChunk(file, "content", axisVector(0, 1f));

        when(voyageEmbeddingClient.embedQuery(anyString()))
                .thenReturn(new QueryEmbeddingResult(axisVector(0, 1f), "voyage-code-3", 100_000));
        when(generationClient.generate(anyString(), anyString(), anyString()))
                .thenReturn(new GenerationResult("content", "claude-sonnet-5", 200_000, 40_000));

        generationService.generate(repository.getId(), "topic", "type");

        List<LlmCallLog> logs = llmCallLogRepository.findAll().stream()
                .filter(log -> log.getRepository() != null && log.getRepository().getId().equals(repository.getId()))
                .toList();

        LlmCallLog embeddingLog = logs.stream().filter(l -> "QUERY_EMBEDDING".equals(l.getPurpose())).findFirst().orElseThrow();
        assertThat(embeddingLog.getEstimatedCost())
                .isNotNull()
                .isEqualTo(llmCostCalculator.estimate("voyage-code-3", 100_000, null));

        LlmCallLog generationLog = logs.stream().filter(l -> "GENERATION".equals(l.getPurpose())).findFirst().orElseThrow();
        assertThat(generationLog.getEstimatedCost())
                .isNotNull()
                .isEqualTo(llmCostCalculator.estimate("claude-sonnet-5", 200_000, 40_000));
    }

    @Test
    void generateRejectsANonReadyRepositoryWithoutCallingEitherLlmClient() {
        Repository repository = repositoryRepository.save(
                new Repository("local:gen-not-ready-" + System.nanoTime(), RepositoryStatus.INDEXING));

        assertThatThrownBy(() -> generationService.generate(repository.getId(), "topic", null))
                .isInstanceOf(RepositoryNotReadyException.class)
                .hasMessageContaining("INDEXING");

        verifyNoInteractions(voyageEmbeddingClient);
        verifyNoInteractions(generationClient);
    }

    @Test
    void generateOnAFailedRepositoryIsAlsoRejected() {
        Repository repository = repositoryRepository.save(
                new Repository("local:gen-failed-" + System.nanoTime(), RepositoryStatus.FAILED));

        assertThatThrownBy(() -> generationService.generate(repository.getId(), "topic", null))
                .isInstanceOf(RepositoryNotReadyException.class);
    }

    @Test
    void generateOnAnUnknownRepositoryIdThrowsNotFound() {
        assertThatThrownBy(() -> generationService.generate(999_999L, "topic", null))
                .isInstanceOf(RepositoryNotFoundException.class);

        verifyNoInteractions(voyageEmbeddingClient);
        verifyNoInteractions(generationClient);
    }

    @Test
    void generateOnARepositoryWithNoEmbeddedChunksFailsFastWithoutCallingSonnet() {
        // READY but nothing indexed yet (or embedding backfill never ran) -- there is no
        // RAG context to generate from, so this must not silently call Sonnet with an
        // empty snippet section.
        Repository repository = readyRepositoryWithSummary("gen-no-chunks", "summary");
        when(voyageEmbeddingClient.embedQuery(anyString()))
                .thenReturn(new QueryEmbeddingResult(axisVector(0, 1f), "voyage-code-3-test", 3));

        assertThatThrownBy(() -> generationService.generate(repository.getId(), "topic", null))
                .isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(generationClient);
    }

    // --- Gap-closing tests added by qa-tester (Week 4 audit) ---

    @Test
    void generateFallsBackToAPlaceholderCacheableBlockWhenTheRepoHasNoSummaryYet() {
        // A repository can be READY (indexing succeeded) but never have completed a
        // hierarchical repo-level summary pass (e.g. it has zero modules) --
        // buildCacheableContext's null-branch was previously never exercised by any test.
        Repository repository = repositoryRepository.save(
                new Repository("local:gen-no-repo-summary-" + System.nanoTime(), RepositoryStatus.READY));
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));
        saveChunk(file, "content", axisVector(0, 1f));

        when(voyageEmbeddingClient.embedQuery(anyString()))
                .thenReturn(new QueryEmbeddingResult(axisVector(0, 1f), "voyage-code-3-test", 3));
        when(generationClient.generate(anyString(), anyString(), anyString()))
                .thenReturn(new GenerationResult("content", "model", 1, 1));

        generationService.generate(repository.getId(), "topic", null);

        ArgumentCaptor<String> cacheableContextCaptor = ArgumentCaptor.forClass(String.class);
        verify(generationClient).generate(anyString(), cacheableContextCaptor.capture(), anyString());
        // Must not crash on the null repoSummaryText, and must not silently send an empty
        // cache block -- a clear placeholder keeps the prompt honest about what Sonnet
        // does/does not know.
        assertThat(cacheableContextCaptor.getValue()).contains("no repository-level summary generated yet");
    }

    @Test
    void generateRejectsABlankGenerationResultWithoutWritingAMaterial() {
        // GenerationService's own defensive check (independent of SonnetGenerationClient's
        // own empty-content-array guard, since GenerationClient is an interface any
        // implementation -- including a test mock -- can violate) was never exercised.
        Repository repository = readyRepositoryWithSummary("gen-blank-content", "summary");
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));
        saveChunk(file, "content", axisVector(0, 1f));

        when(voyageEmbeddingClient.embedQuery(anyString()))
                .thenReturn(new QueryEmbeddingResult(axisVector(0, 1f), "voyage-code-3-test", 3));
        when(generationClient.generate(anyString(), anyString(), anyString()))
                .thenReturn(new GenerationResult("   ", "claude-sonnet-5-test", 100, 0));

        assertThatThrownBy(() -> generationService.generate(repository.getId(), "topic", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("blank content");

        assertThat(learningMaterialRepositoryHasNoRowsFor(repository)).isTrue();
    }

    @Test
    void generateReturnsAllAvailableChunksWithoutErrorWhenFewerChunksExistThanTopK() {
        // top-k defaults to 8 here (no @TestPropertySource override in this nested case) --
        // only 1 chunk exists. findNearestByRepository must not error/pad on a short
        // result, and the prompt/sourceChunkIds must reflect exactly what came back.
        Repository repository = readyRepositoryWithSummary("gen-topk-oversized", "summary");
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "Only.java", "h", "java"));
        CodeChunk onlyChunk = saveChunk(file, "ONLY_CONTENT", axisVector(0, 1f));

        when(voyageEmbeddingClient.embedQuery(anyString()))
                .thenReturn(new QueryEmbeddingResult(axisVector(0, 1f), "voyage-code-3-test", 3));
        when(generationClient.generate(anyString(), anyString(), anyString()))
                .thenReturn(new GenerationResult("content", "model", 1, 1));

        LearningMaterial material = generationService.generate(repository.getId(), "topic", null);

        assertThat(material.getSourceChunkIds()).containsExactly(onlyChunk.getId());
    }

    private boolean learningMaterialRepositoryHasNoRowsFor(Repository repository) {
        return learningMaterialRepository.findByRepositoryIdOrderByCreatedAtDesc(repository.getId()).isEmpty();
    }

    private Repository readyRepositoryWithSummary(String identifierSuffix, String repoSummaryText) {
        Repository repository = new Repository("local:" + identifierSuffix + "-" + System.nanoTime(), RepositoryStatus.READY);
        repository.setRepoSummaryText(repoSummaryText);
        return repositoryRepository.save(repository);
    }

    private CodeChunk saveChunk(SourceFile sourceFile, String content, float[] embedding) {
        CodeChunk chunk = new CodeChunk(sourceFile, content, null, 1, 1);
        chunk.setEmbedding(embedding);
        return codeChunkRepository.save(chunk);
    }

    /** A CodeChunk.EMBEDDING_DIM-length vector, all zero except the given (index, value) pairs. */
    private static float[] axisVector(Object... indexValuePairs) {
        float[] vector = new float[CodeChunk.EMBEDDING_DIM];
        for (int i = 0; i < indexValuePairs.length; i += 2) {
            int index = (Integer) indexValuePairs[i];
            float value = (Float) indexValuePairs[i + 1];
            vector[index] = value;
        }
        return vector;
    }
}
