package com.codelearn.service;

import com.codelearn.domain.CodeChunk;
import com.codelearn.domain.LlmCallLog;
import com.codelearn.domain.Repository;
import com.codelearn.llm.LlmCostCalculator;
import com.codelearn.repository.CodeChunkRepository;
import com.codelearn.repository.LlmCallLogRepository;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * DB-only writes for the Week 3 embedding backfill pass, kept in a separate bean for the
 * same reason as {@link FileIndexWriter} (design §2.d/R9): its {@code @Transactional}
 * method must go through the Spring proxy, and the slow Voyage network call always
 * happens in the caller ({@link IndexingService}) BEFORE this method is invoked, never
 * inside it.
 */
@Service
public class EmbeddingIndexWriter {

    private final CodeChunkRepository codeChunkRepository;
    private final LlmCallLogRepository llmCallLogRepository;
    private final LlmCostCalculator llmCostCalculator;

    public EmbeddingIndexWriter(CodeChunkRepository codeChunkRepository,
                                 LlmCallLogRepository llmCallLogRepository,
                                 LlmCostCalculator llmCostCalculator) {
        this.codeChunkRepository = codeChunkRepository;
        this.llmCallLogRepository = llmCallLogRepository;
        this.llmCostCalculator = llmCostCalculator;
    }

    /**
     * Writes one file's worth of newly-embedded chunks and logs the Voyage call (token
     * count plus a best-effort estimated_cost, null for an unpriced model — Week 4c).
     * {@code chunks} and {@code embeddings} must be index-aligned and same size — the
     * caller ({@link IndexingService}) validates this and the embedding dimension before
     * calling here (fail-fast per design §2.d/R3, never persist a wrong-shaped vector).
     */
    @Transactional
    public void writeEmbeddings(Repository repository, List<CodeChunk> chunks, List<float[]> embeddings,
                                 String model, Integer inputTokens) {
        for (int i = 0; i < chunks.size(); i++) {
            chunks.get(i).setEmbedding(embeddings.get(i));
            codeChunkRepository.save(chunks.get(i));
        }
        // Embedding calls never have output tokens (Voyage bills input only).
        BigDecimal estimatedCost = llmCostCalculator.estimate(model, inputTokens, null);
        llmCallLogRepository.save(new LlmCallLog(repository, model, inputTokens, null, estimatedCost, "EMBEDDING"));
    }
}
