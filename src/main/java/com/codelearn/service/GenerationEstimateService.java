package com.codelearn.service;

import com.codelearn.domain.ModuleSummary;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.llm.AnthropicProperties;
import com.codelearn.llm.LlmCostCalculator;
import com.codelearn.repository.CodeChunkRepository;
import com.codelearn.repository.ModuleSummaryRepository;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.web.dto.GenerationEstimateResponse;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Computes a pre-generation "worst-case ceiling" cost for {@code POST
 * /repositories/{id}/materials} (design doc generation-cost-estimate.md), shown to the
 * user BEFORE they trigger the real, actually-billed Sonnet call. Every term below is
 * chosen so the real prompt this repository would ever produce cannot exceed it (design
 * §② table) -- never an average, never a prediction.
 *
 * <p><b>Structurally cannot make a new LLM/embedding call</b> (design §④ risk 7,
 * CLAUDE.md's "ask before adding a new LLM call" rule): this class deliberately does not
 * depend on {@link com.codelearn.llm.VoyageEmbeddingClient} or
 * {@link com.codelearn.llm.GenerationClient} -- there is no constructor parameter of
 * either type for a future edit to accidentally wire up. Every number it produces comes
 * from already-stored DB rows and config, read here fresh but never re-computed by an
 * external call.
 */
@Service
public class GenerationEstimateService {

    // Duplicated from web.MaterialController.MAX_SECTION_LENGTH /
    // MAX_MATERIAL_TYPE_LENGTH (design §④ risk 4) -- intentional, not an oversight.
    // `service` must not depend on `web` (that would invert the allowed dependency
    // direction, web -> service), so the values are copied here with this comment as the
    // only link between them. If MaterialController's caps ever change without this
    // constant being updated, the ceiling this service reports silently stops being exact
    // -- but the maximum resulting drift is 320 chars =~ 107 tokens =~ $0.0003 at Sonnet
    // list pricing, negligible enough that keeping the layering clean was judged the
    // better trade.
    private static final int MAX_SECTION_LENGTH = 256;
    private static final int MAX_MATERIAL_TYPE_LENGTH = 64;

    // Flat padding constants (design §② table) -- deliberately generous, never trying to
    // sum every literal in GenerationService.buildUserMessage exactly. Each is a one-time
    // (fixed label literals: "Repository: ", "Relevant module summaries:\n", etc, summing
    // to ~123 chars -- review generation-cost-estimate.md minor#1) or per-item (module
    // summary line's "- "/": "/newline separators, code chunk header's "--- "/" ("/") ---\n"
    // separators) allowance. NEITHER of these covers the variable-length identifier or
    // modulePath strings that get concatenated alongside these literals -- those are added
    // as their own exact/ceiling terms below (review minor#1/#2), so this constant's job is
    // now scoped to the fixed literals only, not "whatever slack happens to also cover a
    // typical identifier".
    private static final int BOILERPLATE_PADDING_CHARS = 300;
    private static final int MODULE_SUMMARY_PADDING_CHARS_PER_ITEM = 150;
    private static final int CODE_CHUNK_PADDING_CHARS_PER_ITEM = 250;

    // buildUserMessage substitutes this literal when a module's path is the repository-root
    // pseudo-module ("" -> "(repository root)", GenerationService line 196) -- duplicated
    // here only as a length, never as a rendered string, so the ceiling's label-length term
    // below matches what actually gets concatenated into the real prompt.
    private static final String REPOSITORY_ROOT_MODULE_LABEL = "(repository root)";

    // Deliberately lower than the common ~4 chars/token English-prose heuristic (design
    // §② "토큰 환산") -- a smaller chars-per-token ratio produces a LARGER token estimate
    // for the same character count, keeping this conversion on the over-estimating side
    // required for a true ceiling.
    private static final double CHARS_PER_TOKEN = 3.0;

    private final RepositoryRepository repositoryRepository;
    private final CodeChunkRepository codeChunkRepository;
    private final ModuleSummaryRepository moduleSummaryRepository;
    private final GenerationProperties generationProperties;
    private final AnthropicProperties anthropicProperties;
    private final LlmCostCalculator llmCostCalculator;

    public GenerationEstimateService(RepositoryRepository repositoryRepository,
                                      CodeChunkRepository codeChunkRepository,
                                      ModuleSummaryRepository moduleSummaryRepository,
                                      GenerationProperties generationProperties,
                                      AnthropicProperties anthropicProperties,
                                      LlmCostCalculator llmCostCalculator) {
        this.repositoryRepository = repositoryRepository;
        this.codeChunkRepository = codeChunkRepository;
        this.moduleSummaryRepository = moduleSummaryRepository;
        this.generationProperties = generationProperties;
        this.anthropicProperties = anthropicProperties;
        this.llmCostCalculator = llmCostCalculator;
    }

    /**
     * Same preconditions as {@link GenerationService#generate} (design §② "선행조건 검사는
     * ... 동일한 예외를 재사용") -- if generation itself would be rejected, a cost ceiling
     * for it is meaningless, so this fails the exact same way rather than inventing a
     * different response shape.
     */
    public GenerationEstimateResponse estimate(Long repositoryId) {
        Repository repository = repositoryRepository.findById(repositoryId)
                .orElseThrow(() -> new RepositoryNotFoundException(repositoryId));
        if (repository.getStatus() != RepositoryStatus.READY) {
            throw new RepositoryNotReadyException(repositoryId, repository.getStatus());
        }
        if (codeChunkRepository.countEmbeddedByRepositoryId(repositoryId) == 0) {
            throw new NoIndexedContentException(repositoryId);
        }

        int topK = generationProperties.getTopK();

        int repoSummaryChars = repository.getRepoSummaryText() != null
                ? repository.getRepoSummaryText().length()
                : 0;

        List<ModuleSummary> moduleSummaries = moduleSummaryRepository.findByRepositoryId(repositoryId);
        int moduleCount = Math.min(topK, moduleSummaries.size());
        // "Largest moduleCount summaries" (design §② "가장 긴 K개") -- sort every stored
        // summary's length descending, then take only the top moduleCount before summing,
        // never the other way around.
        long moduleSummaryChars = moduleSummaries.stream()
                .map(ModuleSummary::getSummaryText)
                .filter(Objects::nonNull)
                .map(String::length)
                .sorted(Comparator.reverseOrder())
                .limit(moduleCount)
                .mapToLong(Integer::longValue)
                .sum();
        // Review minor#2: buildUserMessage's per-module line renders the LABEL
        // (moduleSummary.getModulePath(), or "(repository root)" when empty), not
        // summaryText -- that label length was previously uncovered (only the flat 150/item
        // padding stood in for it). moduleCount real rows get selected by RAG similarity, not
        // by path length, so we cannot know in advance which moduleCount labels will be
        // picked -- but every stored row's label is <= the longest label across the FULL
        // population, so longest-label x moduleCount is a true ceiling on the sum of any
        // moduleCount labels, independent of which ones RAG actually selects (same
        // "any K <= largest K" argument the design already uses for summaryText/chunk
        // content, design §②).
        long maxModuleLabelChars = moduleSummaries.stream()
                .map(GenerationEstimateService::moduleLabelLength)
                .mapToLong(Integer::longValue)
                .max()
                .orElse(0L);
        long moduleTotalChars = moduleSummaryChars
                + (long) moduleCount * MODULE_SUMMARY_PADDING_CHARS_PER_ITEM
                + (long) moduleCount * maxModuleLabelChars;

        List<Integer> largestChunkLengths = codeChunkRepository.findLargestEmbeddedContentLengths(repositoryId, topK);
        long chunkContentChars = largestChunkLengths.stream().mapToLong(Integer::longValue).sum();
        long chunkTotalChars = chunkContentChars
                + (long) largestChunkLengths.size() * CODE_CHUNK_PADDING_CHARS_PER_ITEM;

        // Review minor#1: buildUserMessage concatenates the FULL repository.getIdentifier()
        // (up to RequestValidation.MAX_IDENTIFIER_LENGTH=512, web layer -- not duplicated
        // here since this is the already-loaded actual value, not a validation cap) after
        // "Repository: ". The identifier is already loaded on this `repository` instance, so
        // its exact length is added directly -- an exact term, not a padding guess.
        int repositoryIdentifierChars = repository.getIdentifier().length();

        long totalInputChars = GenerationService.SYSTEM_PROMPT.length()
                + repoSummaryChars
                + repositoryIdentifierChars
                + MAX_SECTION_LENGTH
                + MAX_MATERIAL_TYPE_LENGTH
                + BOILERPLATE_PADDING_CHARS
                + moduleTotalChars
                + chunkTotalChars;

        int maxInputTokens = (int) Math.ceil(totalInputChars / CHARS_PER_TOKEN);
        int maxOutputTokens = anthropicProperties.getSonnetMaxTokens();

        String model = anthropicProperties.getSonnetModel();
        BigDecimal maxEstimatedCostUsd = llmCostCalculator.estimate(model, maxInputTokens, maxOutputTokens);

        return new GenerationEstimateResponse(
                repositoryId, model, topK, maxInputTokens, maxOutputTokens, maxEstimatedCostUsd);
    }

    /**
     * Length of the label {@link GenerationService#buildUserMessage} actually renders for a
     * module summary line -- mirrors its {@code modulePath.isEmpty() ? "(repository root)" :
     * modulePath} substitution exactly, but returns only the resulting length (this class
     * never needs the rendered string itself, only a ceiling on it).
     */
    private static int moduleLabelLength(ModuleSummary moduleSummary) {
        String modulePath = moduleSummary.getModulePath();
        return modulePath.isEmpty() ? REPOSITORY_ROOT_MODULE_LABEL.length() : modulePath.length();
    }
}
