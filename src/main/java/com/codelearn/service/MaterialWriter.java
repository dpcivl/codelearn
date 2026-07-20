package com.codelearn.service;

import com.codelearn.domain.LearningMaterial;
import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.Repository;
import com.codelearn.llm.GenerationResult;
import com.codelearn.llm.LlmCostCalculator;
import com.codelearn.llm.QueryEmbeddingResult;
import com.codelearn.repository.LearningMaterialRepository;
import com.codelearn.repository.LlmCallLogRepository;
import java.math.BigDecimal;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * DB-only writes for the generation flow, kept in a separate bean for the same reason as
 * {@code FileIndexWriter}/{@code EmbeddingIndexWriter}/{@code HierarchicalSummaryIndexWriter}
 * (design doc week4-generation-async.md §2.d/R9): its {@code @Transactional} method must
 * go through the Spring proxy, and both slow network calls (Voyage query embedding,
 * Sonnet generation) always happen in the caller ({@code GenerationService}) BEFORE this
 * method is invoked, never inside it.
 *
 * <p>Writes two rows: the {@code learning_material} itself, and one
 * {@code llm_call_log} row per LLM call this generation request made (Sonnet
 * {@code GENERATION} + Voyage {@code QUERY_EMBEDDING}) — each with a best-effort
 * {@code estimated_cost} from {@link LlmCostCalculator}, null for an unpriced model
 * (Week 4c).
 */
@Service
public class MaterialWriter {

    private final LearningMaterialRepository learningMaterialRepository;
    private final LlmCallLogRepository llmCallLogRepository;
    private final LlmCostCalculator llmCostCalculator;

    public MaterialWriter(LearningMaterialRepository learningMaterialRepository,
                           LlmCallLogRepository llmCallLogRepository,
                           LlmCostCalculator llmCostCalculator) {
        this.learningMaterialRepository = learningMaterialRepository;
        this.llmCallLogRepository = llmCallLogRepository;
        this.llmCostCalculator = llmCostCalculator;
    }

    @Transactional
    public LearningMaterial write(Repository repository, String section, String materialType,
                                   GenerationResult generationResult, long[] sourceChunkIds,
                                   QueryEmbeddingResult queryEmbeddingResult) {
        LearningMaterial material = learningMaterialRepository.save(new LearningMaterial(
                repository, section, materialType, generationResult.content(),
                sourceChunkIds, generationResult.model()));

        // Query embedding never has output tokens (Voyage bills input only).
        BigDecimal queryEmbeddingCost = llmCostCalculator.estimate(
                queryEmbeddingResult.model(), queryEmbeddingResult.inputTokens(), null);
        llmCallLogRepository.save(new LlmCallLog(
                repository, queryEmbeddingResult.model(), queryEmbeddingResult.inputTokens(),
                null, queryEmbeddingCost, "QUERY_EMBEDDING"));

        BigDecimal generationCost = llmCostCalculator.estimate(
                generationResult.model(), generationResult.inputTokens(), generationResult.outputTokens());
        llmCallLogRepository.save(new LlmCallLog(
                repository, generationResult.model(), generationResult.inputTokens(),
                generationResult.outputTokens(), generationCost, "GENERATION"));

        return material;
    }
}
