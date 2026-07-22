package com.codelearn.service;

import com.codelearn.domain.CodeChunk;
import com.codelearn.domain.LearningMaterial;
import com.codelearn.domain.ModuleSummary;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.llm.GenerationClient;
import com.codelearn.llm.GenerationResult;
import com.codelearn.llm.LlmUpstreamException;
import com.codelearn.llm.QueryEmbeddingResult;
import com.codelearn.llm.VoyageEmbeddingClient;
import com.codelearn.repository.CodeChunkRepository;
import com.codelearn.repository.ModuleSummaryRepository;
import com.codelearn.repository.RepositoryRepository;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * Orchestrates the generation flow (design doc week4-generation-async.md §2.b/§4.ii):
 * embed the requested section as a query -> RAG top-k chunk search -> gather the stored
 * repo/module summaries for those chunks' modules -> assemble a prompt from summaries +
 * retrieved chunks ONLY (never the whole repository, CLAUDE.md §4 architecture
 * invariant) -> Sonnet generate -> persist via {@link MaterialWriter}. Runs
 * synchronously (design §2.c confirms generation is not async, unlike indexing).
 *
 * <p>Per design R9, both network calls (Voyage query embedding, Sonnet generation)
 * happen here, OUTSIDE any DB transaction; only {@link MaterialWriter}'s short
 * {@code @Transactional} method touches the DB for the actual write.
 */
@Service
public class GenerationService {

    // Package-private (not private): GenerationEstimateService (generation-cost-estimate.md
    // design §②) references this exact literal to compute the pre-generation cost ceiling's
    // fixed system-prompt-length term, so the two never drift apart. Still not public --
    // this is an internal implementation detail of the `service` package, not a web-facing
    // contract.
    static final String SYSTEM_PROMPT = """
            You write a learning material that helps a developer understand part of a \
            code repository. You are given: an overall repository summary, summaries of \
            the specific modules involved, and a handful of retrieved source code \
            snippets relevant to the requested topic. You have NOT seen the rest of the \
            repository -- ground your answer only in the context provided below and do \
            not claim broader knowledge of the codebase. Write the material for the \
            requested topic and, if given, in the style of the requested material type; \
            otherwise write a general explanatory study guide. You may use markdown \
            formatting (headings, lists, code blocks around individual snippets) for \
            structure.""";

    private final RepositoryRepository repositoryRepository;
    private final CodeChunkRepository codeChunkRepository;
    private final ModuleSummaryRepository moduleSummaryRepository;
    private final VoyageEmbeddingClient voyageEmbeddingClient;
    private final GenerationClient generationClient;
    private final MaterialWriter materialWriter;
    private final GenerationProperties properties;

    public GenerationService(RepositoryRepository repositoryRepository,
                              CodeChunkRepository codeChunkRepository,
                              ModuleSummaryRepository moduleSummaryRepository,
                              VoyageEmbeddingClient voyageEmbeddingClient,
                              GenerationClient generationClient,
                              MaterialWriter materialWriter,
                              GenerationProperties properties) {
        this.repositoryRepository = repositoryRepository;
        this.codeChunkRepository = codeChunkRepository;
        this.moduleSummaryRepository = moduleSummaryRepository;
        this.voyageEmbeddingClient = voyageEmbeddingClient;
        this.generationClient = generationClient;
        this.materialWriter = materialWriter;
        this.properties = properties;
    }

    public LearningMaterial generate(Long repositoryId, String section, String materialType) {
        Repository repository = repositoryRepository.findById(repositoryId)
                .orElseThrow(() -> new RepositoryNotFoundException(repositoryId));
        if (repository.getStatus() != RepositoryStatus.READY) {
            throw new RepositoryNotReadyException(repositoryId, repository.getStatus());
        }
        // Prevention check (design doc cost-report-failed-bucket.md §②A) -- deliberately
        // BEFORE the try block, alongside the READY check above: this is a precondition
        // failure, not a call failure, so there is nothing yet for
        // materialWriter.writeFailedCallLogs to salvage. Blocks the Voyage query-embedding
        // spend entirely for a repository with zero RAG content, instead of paying for the
        // embedding first and only then discovering findNearestByRepository has nothing to
        // search (the pre-existing behavior this replaces).
        if (codeChunkRepository.countEmbeddedByRepositoryId(repositoryId) == 0) {
            throw new NoIndexedContentException(repositoryId);
        }

        // Declared outside the try block on purpose (design doc
        // generation-failure-handling.md §②C-2): whichever of these got assigned before a
        // failure is exactly the cost information the catch block below can still salvage.
        QueryEmbeddingResult queryEmbedding = null;
        GenerationResult generationResult = null;
        try {
            // Slow external call — deliberately outside any @Transactional scope (R9).
            queryEmbedding = voyageEmbeddingClient.embedQuery(section);

            List<CodeChunk> chunks = codeChunkRepository.findNearestByRepository(
                    repositoryId, queryEmbedding.embedding(), properties.getTopK());
            if (chunks.isEmpty()) {
                // Deliberately KEPT even though the countEmbeddedByRepositoryId() check
                // above already covers the common case (design doc
                // cost-report-failed-bucket.md §②A) -- these two calls are not wrapped in
                // one transaction (R9: slow external calls, including the Voyage call in
                // between, must stay outside @Transactional), so a concurrent re-index
                // deleting this repository's chunks (deleteBySourceFileId) between the
                // existence check and this query is a real, if rare, race. Same exception/
                // HTTP status either way -- no behavior difference to the caller, just a
                // defensive backstop against sending Sonnet an empty snippet section.
                throw new NoIndexedContentException(repositoryId);
            }

            List<ModuleSummary> relevantModuleSummaries = relevantModuleSummaries(repositoryId, chunks);
            // The repo summary is split into its own "cacheable" block (design §2.e, Week
            // 4c) -- it is the only part of the prompt that repeats unchanged across multiple
            // generation requests for this repository, so it is what SonnetGenerationClient
            // marks with cache_control. Everything else (section/materialType/module
            // summaries/chunks) varies per request and stays in userMessage, uncached.
            String cacheableContext = buildCacheableContext(repository);
            String userMessage = buildUserMessage(repository, section, materialType, relevantModuleSummaries, chunks);

            // Slow external call — deliberately outside any @Transactional scope (R9).
            generationResult = generationClient.generate(SYSTEM_PROMPT, cacheableContext, userMessage);
            if (generationResult.content() == null || generationResult.content().isBlank()) {
                // Defensive check independent of SonnetGenerationClient's own guard (any
                // GenerationClient implementation, including a test mock, could violate
                // this) -- classified the same as an unusable Sonnet response (design §A
                // #4), so it carries the usage generationResult already has instead of a
                // bare IllegalStateException that ApiExceptionHandler would not map to 502.
                throw new LlmUpstreamException(
                        "Sonnet returned blank content for repository id " + repositoryId,
                        "GENERATION_FAILED", generationResult.model(),
                        generationResult.inputTokens(), generationResult.outputTokens());
            }

            long[] sourceChunkIds = chunks.stream().mapToLong(CodeChunk::getId).toArray();
            return materialWriter.write(
                    repository, section, materialType, generationResult, sourceChunkIds, queryEmbedding);
        } catch (RuntimeException failure) {
            // Pure logging side effect -- never changes what gets rethrown, so it cannot
            // affect which HTTP status ApiExceptionHandler ultimately picks (design §④).
            materialWriter.writeFailedCallLogs(repository, queryEmbedding, generationResult, failure);
            throw failure;
        }
    }

    /**
     * Only the module_summary rows for modules the retrieved chunks actually belong to
     * (deduplicated) — never every module in the repository (design §2.b step 3, the
     * "not the whole repo" boundary applies here too, not just to raw source).
     */
    private List<ModuleSummary> relevantModuleSummaries(Long repositoryId, List<CodeChunk> chunks) {
        Set<String> modulePaths = chunks.stream()
                .map(chunk -> modulePathOf(chunk.getSourceFile().getPath()))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        return moduleSummaryRepository.findByRepositoryId(repositoryId).stream()
                .filter(moduleSummary -> modulePaths.contains(moduleSummary.getModulePath()))
                .toList();
    }

    /**
     * The one prompt block that is stable across multiple generation requests for the
     * same repository (design §2.e) — the repo-level summary, which does not depend on
     * {@code section}/{@code materialType}/the retrieved chunks. Sent to
     * {@link com.codelearn.llm.GenerationClient} as its own {@code cacheableContext}
     * parameter, kept as a standalone string (not appended into {@link #buildUserMessage})
     * specifically so {@code SonnetGenerationClient} can mark it with Anthropic's
     * {@code cache_control} independently of the rest of the prompt.
     */
    private static String buildCacheableContext(Repository repository) {
        return "Repository summary:\n" + (repository.getRepoSummaryText() != null
                ? repository.getRepoSummaryText()
                : "(no repository-level summary generated yet)");
    }

    private static String buildUserMessage(Repository repository, String section, String materialType,
                                            List<ModuleSummary> moduleSummaries, List<CodeChunk> chunks) {
        StringBuilder message = new StringBuilder();
        message.append("Repository: ").append(repository.getIdentifier()).append('\n');
        message.append("Requested topic/section: ").append(section).append('\n');
        message.append("Requested material type: ")
                .append(materialType != null && !materialType.isBlank() ? materialType : "(unspecified)")
                .append("\n\n");

        message.append("Relevant module summaries:\n");
        if (moduleSummaries.isEmpty()) {
            message.append("(none)\n");
        } else {
            for (ModuleSummary moduleSummary : moduleSummaries) {
                String label = moduleSummary.getModulePath().isEmpty() ? "(repository root)" : moduleSummary.getModulePath();
                message.append("- ").append(label).append(": ").append(moduleSummary.getSummaryText()).append('\n');
            }
        }
        message.append('\n');

        message.append("Relevant code snippets:\n");
        for (CodeChunk chunk : chunks) {
            message.append("--- ").append(chunk.getSourceFile().getPath());
            if (chunk.getSymbolName() != null) {
                message.append(" (").append(chunk.getSymbolName()).append(')');
            }
            message.append(" ---\n");
            message.append(chunk.getContent()).append("\n\n");
        }

        return message.toString();
    }

    /** Module boundary = a file's immediate parent directory. Duplicated from IndexingService
     * (same "rule of three" tolerance already applied to the Haiku hierarchical-summary
     * client's request/response duplication — two call sites do not yet justify an extraction). */
    private static String modulePathOf(String filePath) {
        int lastSlash = filePath.lastIndexOf('/');
        return lastSlash < 0 ? "" : filePath.substring(0, lastSlash);
    }
}
