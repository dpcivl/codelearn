package com.codelearn.service;

import com.codelearn.domain.LearningMaterial;
import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.Repository;
import com.codelearn.llm.GenerationResult;
import com.codelearn.llm.LlmCostCalculator;
import com.codelearn.llm.LlmUpstreamException;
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

    private static final String QUERY_EMBEDDING_PURPOSE = "QUERY_EMBEDDING";
    private static final String GENERATION_PURPOSE = "GENERATION";
    private static final String QUERY_EMBEDDING_FAILED_PURPOSE = "QUERY_EMBEDDING_FAILED";
    private static final String GENERATION_FAILED_PURPOSE = "GENERATION_FAILED";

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

        logQueryEmbedding(repository, queryEmbeddingResult.model(), queryEmbeddingResult.inputTokens(),
                QUERY_EMBEDDING_PURPOSE);
        logGeneration(repository, generationResult.model(), generationResult.inputTokens(),
                generationResult.outputTokens(), GENERATION_PURPOSE);

        return material;
    }

    /**
     * Failure-path cost accounting (design doc generation-failure-handling.md §②C): writes
     * whatever {@code llm_call_log} rows can be salvaged from an otherwise-failed
     * {@code GenerationService.generate} call, using {@code *_FAILED} purposes so
     * {@code CostReportService}'s purpose-based grouping buckets these separately from
     * successful calls with zero extra code there. Reuses the exact same
     * {@link #logQueryEmbedding}/{@link #logGeneration} helpers {@link #write} calls, so
     * the cost computation can never drift between the success and failure paths.
     *
     * <p>Every row here gets the {@code _FAILED} purpose regardless of whether that
     * particular vendor call itself succeeded or failed — the distinguishing fact this
     * method records is that the overall generation request failed, not which individual
     * call was the proximate cause (deliberate simplification over trying to infer that from
     * the exception type, design §②C-5).
     *
     * <p>Called by {@code GenerationService.generate} from a catch block, immediately
     * before the original exception is rethrown unchanged — this method is a pure logging
     * side effect and has no bearing on what HTTP status the caller eventually sees (that
     * is decided solely by {@code web.ApiExceptionHandler} matching on the exception's own
     * type).
     *
     * @param queryEmbeddingResult non-null iff the Voyage query embedding call itself
     *                             returned successfully before the failure occurred
     * @param generationResult     non-null iff the Sonnet generation call itself returned
     *                             successfully (built a {@code GenerationResult}) before
     *                             the failure occurred
     * @param failure               the exception that ended the request; when
     *                              {@code generationResult} is null, an
     *                              {@link LlmUpstreamException} carrying usage here means
     *                              the vendor call responded (and was billed) but its
     *                              content could not be used — that usage is otherwise lost
     */
    @Transactional
    public void writeFailedCallLogs(Repository repository, QueryEmbeddingResult queryEmbeddingResult,
                                     GenerationResult generationResult, RuntimeException failure) {
        if (queryEmbeddingResult != null) {
            logQueryEmbedding(repository, queryEmbeddingResult.model(), queryEmbeddingResult.inputTokens(),
                    QUERY_EMBEDDING_FAILED_PURPOSE);
        }
        if (generationResult != null) {
            logGeneration(repository, generationResult.model(), generationResult.inputTokens(),
                    generationResult.outputTokens(), GENERATION_FAILED_PURPOSE);
        } else if (failure instanceof LlmUpstreamException llmUpstreamException && llmUpstreamException.hasUsage()) {
            // purpose() is read straight off the exception (already "QUERY_EMBEDDING_FAILED"
            // or "GENERATION_FAILED" depending on which vendor call actually threw it) rather
            // than assumed here, so this branch is correct for either call site.
            logCallLog(repository, llmUpstreamException.model(), llmUpstreamException.inputTokens(),
                    llmUpstreamException.outputTokens(), llmUpstreamException.purpose());
        }
    }

    // Query embedding never has output tokens (Voyage bills input only).
    private void logQueryEmbedding(Repository repository, String model, Integer inputTokens, String purpose) {
        logCallLog(repository, model, inputTokens, null, purpose);
    }

    private void logGeneration(Repository repository, String model, Integer inputTokens, Integer outputTokens,
                                String purpose) {
        logCallLog(repository, model, inputTokens, outputTokens, purpose);
    }

    private void logCallLog(Repository repository, String model, Integer inputTokens, Integer outputTokens,
                             String purpose) {
        BigDecimal cost = llmCostCalculator.estimate(model, inputTokens, outputTokens);
        llmCallLogRepository.save(new LlmCallLog(repository, model, inputTokens, outputTokens, cost, purpose));
    }
}
