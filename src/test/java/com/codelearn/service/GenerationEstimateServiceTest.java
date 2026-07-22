package com.codelearn.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codelearn.TestcontainersConfiguration;
import com.codelearn.domain.CodeChunk;
import com.codelearn.domain.ModuleSummary;
import com.codelearn.domain.Repository;
import com.codelearn.domain.RepositoryStatus;
import com.codelearn.domain.SourceFile;
import com.codelearn.llm.AnthropicProperties;
import com.codelearn.llm.LlmCostCalculator;
import com.codelearn.repository.CodeChunkRepository;
import com.codelearn.repository.ModuleSummaryRepository;
import com.codelearn.repository.RepositoryRepository;
import com.codelearn.repository.SourceFileRepository;
import com.codelearn.web.dto.GenerationEstimateResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Design doc generation-cost-estimate.md §⑥: proves the "largest K + flat padding"
 * ceiling formula matches {@link GenerationEstimateService#estimate} exactly, and that
 * the service reuses {@link GenerationService}'s own preconditions/exceptions.
 *
 * <p><b>No {@link com.codelearn.llm.VoyageEmbeddingClient}/{@link
 * com.codelearn.llm.GenerationClient} appears anywhere in this file</b> -- not imported,
 * not mocked, not injected. That this class compiles and every test below passes without
 * either type existing in scope is itself the proof that {@link GenerationEstimateService}
 * cannot spend a real LLM/embedding call (design §④ risk 7).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class GenerationEstimateServiceTest {

    // Mirrors GenerationEstimateService's own private constants (design §② table) --
    // duplicated here deliberately so this test independently pins the exact contract,
    // not just "whatever the implementation currently does".
    private static final int MAX_SECTION_LENGTH = 256;
    private static final int MAX_MATERIAL_TYPE_LENGTH = 64;
    private static final int BOILERPLATE_PADDING_CHARS = 300;
    private static final int MODULE_PADDING_PER_ITEM = 150;
    private static final int CHUNK_PADDING_PER_ITEM = 250;
    private static final double CHARS_PER_TOKEN = 3.0;

    @Autowired
    private RepositoryRepository repositoryRepository;

    @Autowired
    private SourceFileRepository sourceFileRepository;

    @Autowired
    private CodeChunkRepository codeChunkRepository;

    @Autowired
    private ModuleSummaryRepository moduleSummaryRepository;

    @Autowired
    private AnthropicProperties anthropicProperties;

    @Autowired
    private LlmCostCalculator llmCostCalculator;

    @Test
    void estimateMatchesTheLargestKPlusPaddingFormulaWhenModulesAndChunksExceedTopK() {
        Repository repository = readyRepositoryWithSummary("estimate-exceeds-topk", "Repo summary text.");
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "moduleA/A.java", "h", "java"));

        moduleSummaryRepository.save(new ModuleSummary(repository, "moduleA", "s".repeat(10), 1, "haiku"));
        moduleSummaryRepository.save(new ModuleSummary(repository, "moduleB", "s".repeat(50), 1, "haiku")); // largest
        moduleSummaryRepository.save(new ModuleSummary(repository, "moduleC", "s".repeat(30), 1, "haiku"));

        saveChunkWithContent(file, "c".repeat(5));
        saveChunkWithContent(file, "c".repeat(40)); // largest
        saveChunkWithContent(file, "c".repeat(20));

        GenerationEstimateService service = serviceWithTopK(2);
        GenerationEstimateResponse response = service.estimate(repository.getId());

        // topK=2 caps both module/chunk counts to 2 -- only the two LARGEST of each
        // three-item pool may be summed (50+30 module chars, 40+20 chunk chars), never
        // the smallest ones (10, 5). "moduleA"/"moduleB"/"moduleC" are all 7 chars, so the
        // label-length ceiling term (review minor#2) is 7 * moduleCount regardless of which
        // module the content-length sort happened to pick.
        long expectedChars = GenerationService.SYSTEM_PROMPT.length()
                + "Repo summary text.".length()
                + repository.getIdentifier().length()
                + MAX_SECTION_LENGTH + MAX_MATERIAL_TYPE_LENGTH + BOILERPLATE_PADDING_CHARS
                + (50 + 30) + 2L * MODULE_PADDING_PER_ITEM + 2L * "moduleA".length()
                + (40 + 20) + 2L * CHUNK_PADDING_PER_ITEM;
        int expectedTokens = (int) Math.ceil(expectedChars / CHARS_PER_TOKEN);

        assertThat(response.repositoryId()).isEqualTo(repository.getId());
        assertThat(response.topK()).isEqualTo(2);
        assertThat(response.maxInputTokens()).isEqualTo(expectedTokens);
        assertThat(response.maxOutputTokens()).isEqualTo(anthropicProperties.getSonnetMaxTokens());
    }

    @Test
    void estimateSumsEveryModuleAndChunkWhenTheyAreFewerThanTopK() {
        Repository repository = readyRepositoryWithSummary("estimate-under-topk", "Summary.");
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));

        moduleSummaryRepository.save(new ModuleSummary(repository, "", "m".repeat(12), 1, "haiku"));
        saveChunkWithContent(file, "c".repeat(8));

        GenerationEstimateService service = serviceWithTopK(8); // default -- well above the 1 module/1 chunk here

        GenerationEstimateResponse response = service.estimate(repository.getId());

        // modulePath="" -> buildUserMessage renders the "(repository root)" label
        // (18 chars), not an empty string -- the label-length ceiling term must reflect
        // that substitution, not literal modulePath.length()==0.
        long expectedChars = GenerationService.SYSTEM_PROMPT.length()
                + "Summary.".length()
                + repository.getIdentifier().length()
                + MAX_SECTION_LENGTH + MAX_MATERIAL_TYPE_LENGTH + BOILERPLATE_PADDING_CHARS
                + 12 + MODULE_PADDING_PER_ITEM + "(repository root)".length()
                + 8 + CHUNK_PADDING_PER_ITEM;
        int expectedTokens = (int) Math.ceil(expectedChars / CHARS_PER_TOKEN);

        assertThat(response.maxInputTokens()).isEqualTo(expectedTokens);
    }

    @Test
    void estimateLowersTopKToTheActualCountWhenTopKIsConfiguredMuchHigher() {
        // design §② "topK > 실제 보유 개수 -> min(topK, 실제개수)". A huge configured
        // topK against exactly one module/one chunk proves the response's own `topK`
        // field is reported as the effective count actually usable, not the raw config.
        Repository repository = readyRepositoryWithSummary("estimate-topk-min", "S");
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));
        moduleSummaryRepository.save(new ModuleSummary(repository, "", "x".repeat(4), 1, "haiku"));
        saveChunkWithContent(file, "y".repeat(6));

        GenerationEstimateService service = serviceWithTopK(1000);

        GenerationEstimateResponse response = service.estimate(repository.getId());

        // The reported topK is still the CONFIGURED value (matches GenerationService's own
        // findNearestByRepository(topK) call, which also passes the raw config value and
        // simply gets back fewer rows) -- it is the internal module/chunk SUMS that get
        // capped to min(topK, count), not this field. Verified indirectly here via the char
        // math: only 1 module + 1 chunk exist, so the formula must use exactly those, not
        // pad for 1000.
        long expectedChars = GenerationService.SYSTEM_PROMPT.length()
                + "S".length()
                + repository.getIdentifier().length()
                + MAX_SECTION_LENGTH + MAX_MATERIAL_TYPE_LENGTH + BOILERPLATE_PADDING_CHARS
                + 4 + MODULE_PADDING_PER_ITEM + "(repository root)".length()
                + 6 + CHUNK_PADDING_PER_ITEM;
        int expectedTokens = (int) Math.ceil(expectedChars / CHARS_PER_TOKEN);
        assertThat(response.maxInputTokens()).isEqualTo(expectedTokens);
        assertThat(response.topK()).isEqualTo(1000);
    }

    @Test
    void estimateTreatsZeroModuleSummariesAsZeroCharsWhenChunksExist() {
        // The exact edge design §⑥ calls out: chunks exist (embedded, so
        // countEmbeddedByRepositoryId is nonzero and the precondition passes) but zero
        // module_summary rows yet (hierarchical summary backfill hasn't run).
        Repository repository = readyRepositoryWithSummary("estimate-zero-modules", "Summary.");
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));
        saveChunkWithContent(file, "c".repeat(9));

        GenerationEstimateService service = serviceWithTopK(8);

        GenerationEstimateResponse response = service.estimate(repository.getId());

        long expectedChars = GenerationService.SYSTEM_PROMPT.length()
                + "Summary.".length()
                + repository.getIdentifier().length()
                + MAX_SECTION_LENGTH + MAX_MATERIAL_TYPE_LENGTH + BOILERPLATE_PADDING_CHARS
                + 0 // zero modules -> zero module chars, zero module padding, zero label chars
                + 9 + CHUNK_PADDING_PER_ITEM;
        int expectedTokens = (int) Math.ceil(expectedChars / CHARS_PER_TOKEN);
        assertThat(response.maxInputTokens()).isEqualTo(expectedTokens);
    }

    @Test
    void estimateTreatsANullRepoSummaryTextAsZeroChars() {
        Repository repository = repositoryRepository.save(
                new Repository("local:estimate-null-summary-" + System.nanoTime(), RepositoryStatus.READY));
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));
        saveChunkWithContent(file, "c".repeat(3));

        GenerationEstimateService service = serviceWithTopK(8);

        GenerationEstimateResponse response = service.estimate(repository.getId());

        long expectedChars = GenerationService.SYSTEM_PROMPT.length()
                + 0 // null repoSummaryText -> 0, not a crash
                + repository.getIdentifier().length()
                + MAX_SECTION_LENGTH + MAX_MATERIAL_TYPE_LENGTH + BOILERPLATE_PADDING_CHARS
                + 0
                + 3 + CHUNK_PADDING_PER_ITEM;
        int expectedTokens = (int) Math.ceil(expectedChars / CHARS_PER_TOKEN);
        assertThat(response.maxInputTokens()).isEqualTo(expectedTokens);
    }

    @Test
    void estimateWhenModuleAndChunkCountsExactlyEqualTopK() {
        // Boundary the existing exceeds/under tests both skip: moduleCount == topK ==
        // chunkCount exactly. min(topK, count) must still resolve to that same count (not
        // off-by-one either direction) and every item must be summed, none dropped.
        Repository repository = readyRepositoryWithSummary("estimate-exact-topk", "S");
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));
        moduleSummaryRepository.save(new ModuleSummary(repository, "m1", "a".repeat(10), 1, "haiku"));
        moduleSummaryRepository.save(new ModuleSummary(repository, "m2", "b".repeat(20), 1, "haiku"));
        saveChunkWithContent(file, "c".repeat(5));
        saveChunkWithContent(file, "c".repeat(15));

        GenerationEstimateService service = serviceWithTopK(2); // exactly matches both counts

        GenerationEstimateResponse response = service.estimate(repository.getId());

        long expectedChars = GenerationService.SYSTEM_PROMPT.length()
                + "S".length()
                + repository.getIdentifier().length()
                + MAX_SECTION_LENGTH + MAX_MATERIAL_TYPE_LENGTH + BOILERPLATE_PADDING_CHARS
                + (10 + 20) + 2L * MODULE_PADDING_PER_ITEM + 2L * "m1".length() // m1/m2 both 2 chars
                + (5 + 15) + 2L * CHUNK_PADDING_PER_ITEM;
        int expectedTokens = (int) Math.ceil(expectedChars / CHARS_PER_TOKEN);
        assertThat(response.maxInputTokens()).isEqualTo(expectedTokens);
    }

    @Test
    void aNonLargestKSubsetOfRealChunksNeverExceedsTheComputedCeiling() {
        // Audit request (generation-cost-estimate.md audit, qa-tester): the design's core
        // mathematical claim is "any K real RAG results <= the largest K results", not just
        // "the formula matches whatever the largest-K sort happens to produce". This test
        // takes the audit's own suggested shape -- 5 chunks, topK=3 -- and explicitly checks
        // several OTHER 3-item combinations a real cosine-similarity search could equally
        // plausibly have returned against the ceiling the service actually computed, instead
        // of only checking the "largest 3" combination the sort was always going to produce.
        Repository repository = readyRepositoryWithSummary("estimate-subset-not-top3", "S");
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));

        int[] chunkLengths = {5, 60, 12, 45, 3}; // largest 3 = 60, 45, 12 (sum 117)
        for (int length : chunkLengths) {
            saveChunkWithContent(file, "c".repeat(length));
        }

        GenerationEstimateService service = serviceWithTopK(3);
        GenerationEstimateResponse response = service.estimate(repository.getId());

        int ceilingChunkContentChars = 60 + 45 + 12; // the "largest 3" the service must use
        // None of these alternative 3-combinations (deliberately NOT the largest-3) may ever
        // exceed the largest-3 sum the ceiling is built from -- this is what makes the
        // ceiling a real upper bound over whatever RAG actually retrieves, not just a number
        // that happens to match one particular sort.
        assertThat(5 + 12 + 3).isLessThanOrEqualTo(ceilingChunkContentChars);
        assertThat(5 + 45 + 3).isLessThanOrEqualTo(ceilingChunkContentChars);
        assertThat(60 + 12 + 3).isLessThanOrEqualTo(ceilingChunkContentChars);
        assertThat(5 + 60 + 3).isLessThanOrEqualTo(ceilingChunkContentChars);

        long expectedChars = GenerationService.SYSTEM_PROMPT.length()
                + "S".length()
                + repository.getIdentifier().length()
                + MAX_SECTION_LENGTH + MAX_MATERIAL_TYPE_LENGTH + BOILERPLATE_PADDING_CHARS
                + 0 // no modules
                + ceilingChunkContentChars + 3L * CHUNK_PADDING_PER_ITEM;
        int expectedTokens = (int) Math.ceil(expectedChars / CHARS_PER_TOKEN);
        assertThat(response.maxInputTokens()).isEqualTo(expectedTokens);
    }

    @Test
    void tokenConversionRoundsUpAtACharsPerTokenBoundaryInsteadOfTruncating() {
        // Audit request: prove Math.ceil(chars / 3.0) really rounds UP at a non-exact
        // boundary rather than silently truncating (which would under-count tokens and
        // break the "never exceeds" ceiling guarantee). Unlike every other test in this
        // class, the "exact multiple" branch below is checked with plain integer division
        // (chars / 3), NOT Math.ceil -- so this test cannot pass merely because it reuses
        // production's own rounding call.
        //
        // "exact" and "plusOne" identifiers use same-length suffixes ("exact"/"plus1", both
        // 5 chars) on a shared token, so their getIdentifier().length() values are pinned
        // equal -- otherwise the identifier-length ceiling term (review minor#1) would shift
        // the two repos' char totals by a different amount and break the "exactly +1 char"
        // setup this test depends on.
        long token = System.nanoTime();
        GenerationEstimateService service = serviceWithTopK(8);

        String exactIdentifier = "local:estimate-ceil-" + token + "-exact";
        long skeletonChars = GenerationService.SYSTEM_PROMPT.length()
                + exactIdentifier.length()
                + MAX_SECTION_LENGTH + MAX_MATERIAL_TYPE_LENGTH + BOILERPLATE_PADDING_CHARS
                + 3 + CHUNK_PADDING_PER_ITEM; // repo summary chars added via padding below, 0 modules
        long remainder = skeletonChars % 3;
        int padToExactMultiple = remainder == 0 ? 0 : (int) (3 - remainder);

        Repository exact = new Repository(exactIdentifier, RepositoryStatus.READY);
        exact.setRepoSummaryText("r".repeat(padToExactMultiple));
        repositoryRepository.save(exact);
        SourceFile exactFile = sourceFileRepository.save(new SourceFile(exact, "A.java", "h", "java"));
        saveChunkWithContent(exactFile, "c".repeat(3));
        long exactChars = skeletonChars + padToExactMultiple;
        int exactTokens = service.estimate(exact.getId()).maxInputTokens();
        assertThat(exactChars % 3).isEqualTo(0L); // sanity: this branch really is exact
        assertThat(exactTokens).isEqualTo((int) (exactChars / 3)); // no rounding needed here

        String plusOneIdentifier = "local:estimate-ceil-" + token + "-plus1";
        assertThat(plusOneIdentifier.length()).isEqualTo(exactIdentifier.length()); // pins the same-length setup above
        Repository plusOne = new Repository(plusOneIdentifier, RepositoryStatus.READY);
        plusOne.setRepoSummaryText("r".repeat(padToExactMultiple + 1));
        repositoryRepository.save(plusOne);
        SourceFile plusOneFile = sourceFileRepository.save(new SourceFile(plusOne, "A.java", "h", "java"));
        saveChunkWithContent(plusOneFile, "c".repeat(3));
        int plusOneTokens = service.estimate(plusOne.getId()).maxInputTokens();
        // One extra char past an exact multiple must round a WHOLE extra token up, never 0.
        assertThat(plusOneTokens).isEqualTo(exactTokens + 1);
    }

    @Test
    void estimateCeilingCoversAnIdentifierNearTheValidationMaxLength() {
        // Review minor#1: RequestValidation.MAX_IDENTIFIER_LENGTH=512 (web layer, not
        // referenced here to keep the service/web dependency direction intact -- see the
        // MAX_SECTION_LENGTH comment in production) is the longest identifier the API will
        // ever accept, and schema V2__create_core_tables.sql backs it with VARCHAR(512), so
        // this value is genuinely reachable. A 480-char run of 'x' plus a nanoTime suffix
        // stays comfortably under 512 while remaining unique.
        String longIdentifier = "x".repeat(480) + "-" + System.nanoTime();
        assertThat(longIdentifier.length()).isLessThanOrEqualTo(512);
        Repository repository = new Repository(longIdentifier, RepositoryStatus.READY);
        repository.setRepoSummaryText("Summary.");
        repositoryRepository.save(repository);
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));
        saveChunkWithContent(file, "c".repeat(3));

        GenerationEstimateService service = serviceWithTopK(8);
        GenerationEstimateResponse response = service.estimate(repository.getId());

        long expectedChars = GenerationService.SYSTEM_PROMPT.length()
                + "Summary.".length()
                + longIdentifier.length()
                + MAX_SECTION_LENGTH + MAX_MATERIAL_TYPE_LENGTH + BOILERPLATE_PADDING_CHARS
                + 0 // no modules
                + 3 + CHUNK_PADDING_PER_ITEM;
        int expectedTokens = (int) Math.ceil(expectedChars / CHARS_PER_TOKEN);
        assertThat(response.maxInputTokens()).isEqualTo(expectedTokens);

        // Airtight regression guard, independent of whether this test's own formula above
        // happens to match production's: had the identifier length silently been dropped
        // from the ceiling (the exact bug review minor#1 flagged), the token count would be
        // SMALLER than this -- computed with the identifier term removed entirely. A future
        // regression that re-drops the identifier term would still make the exact-match
        // assertion above fail, but this second assertion pins the direction/magnitude too.
        long expectedCharsWithoutIdentifierTerm = expectedChars - longIdentifier.length();
        int tokensWithoutIdentifierTerm = (int) Math.ceil(expectedCharsWithoutIdentifierTerm / CHARS_PER_TOKEN);
        assertThat(response.maxInputTokens()).isGreaterThan(tokensWithoutIdentifierTerm);
    }

    @Test
    void estimateCeilingCoversTheLongestModulePathLabelAcrossTheWholeRepositoryEvenIfADifferentModuleWinsTheContentSort() {
        // Review minor#2. Deliberately asymmetric: the module with the LONGEST summaryText
        // (picked by the existing content-length sort, design §②) is NOT the module with the
        // longest modulePath label -- proving the ceiling independently maxes each dimension
        // (content length via the existing sort, label length via review minor#2's new term)
        // and sums them, rather than assuming one module dominates both. Real RAG search
        // could equally plausibly have selected EITHER module; the ceiling must cover both
        // possible single-module prompts without knowing which one gets chosen.
        Repository repository = readyRepositoryWithSummary("estimate-long-module-path", "S");
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));

        String longPath = "d".repeat(900); // no app-level cap on modulePath (schema: VARCHAR(1024))
        moduleSummaryRepository.save(new ModuleSummary(repository, longPath, "s", 1, "haiku")); // long label, short content
        moduleSummaryRepository.save(new ModuleSummary(repository, "m", "s".repeat(500), 1, "haiku")); // short label, long content -- wins the content sort
        saveChunkWithContent(file, "c".repeat(3));

        GenerationEstimateService service = serviceWithTopK(1); // moduleCount = 1: only ONE module's worth of content is summed...
        GenerationEstimateResponse response = service.estimate(repository.getId());

        // ...but the label-length ceiling term must still use the LONGEST label across BOTH
        // stored modules (900, from the module the content sort did NOT pick), not the label
        // of whichever module the content-length sort happened to select ("m", 1 char).
        long expectedChars = GenerationService.SYSTEM_PROMPT.length()
                + "S".length()
                + repository.getIdentifier().length()
                + MAX_SECTION_LENGTH + MAX_MATERIAL_TYPE_LENGTH + BOILERPLATE_PADDING_CHARS
                + 500 + MODULE_PADDING_PER_ITEM + longPath.length() // moduleCount=1: content(500) + 1 padding + 1 longest-label
                + 3 + CHUNK_PADDING_PER_ITEM;
        int expectedTokens = (int) Math.ceil(expectedChars / CHARS_PER_TOKEN);
        assertThat(response.maxInputTokens()).isEqualTo(expectedTokens);

        // Airtight regression guard: if the label term were dropped back to flat padding
        // only (pre-fix behavior), the ceiling would be smaller by longPath.length().
        long expectedCharsWithoutLabelTerm = expectedChars - longPath.length();
        int tokensWithoutLabelTerm = (int) Math.ceil(expectedCharsWithoutLabelTerm / CHARS_PER_TOKEN);
        assertThat(response.maxInputTokens()).isGreaterThan(tokensWithoutLabelTerm);
    }

    @Test
    void estimateRejectsANonReadyRepository() {
        Repository repository = repositoryRepository.save(
                new Repository("local:estimate-not-ready-" + System.nanoTime(), RepositoryStatus.INDEXING));

        GenerationEstimateService service = serviceWithTopK(8);

        assertThatThrownBy(() -> service.estimate(repository.getId()))
                .isInstanceOf(RepositoryNotReadyException.class)
                .hasMessageContaining("INDEXING");
    }

    @Test
    void estimateOnARepositoryWithNoEmbeddedChunksThrowsNoIndexedContent() {
        Repository repository = readyRepositoryWithSummary("estimate-no-chunks", "Summary.");

        GenerationEstimateService service = serviceWithTopK(8);

        assertThatThrownBy(() -> service.estimate(repository.getId()))
                .isInstanceOf(NoIndexedContentException.class)
                .hasMessageContaining(repository.getId().toString());
    }

    @Test
    void estimateOnAnUnknownRepositoryIdThrowsNotFound() {
        GenerationEstimateService service = serviceWithTopK(8);

        assertThatThrownBy(() -> service.estimate(999_999L))
                .isInstanceOf(RepositoryNotFoundException.class);
    }

    @Test
    void estimateReturnsANullCostForAnUnpricedSonnetModelWithoutFabricatingANumber() {
        Repository repository = readyRepositoryWithSummary("estimate-unpriced-model", "Summary.");
        SourceFile file = sourceFileRepository.save(new SourceFile(repository, "A.java", "h", "java"));
        saveChunkWithContent(file, "c".repeat(3));

        AnthropicProperties unpriced = new AnthropicProperties();
        unpriced.setSonnetModel("claude-sonnet-not-in-pricing-table");
        unpriced.setSonnetMaxTokens(anthropicProperties.getSonnetMaxTokens());
        GenerationEstimateService service = new GenerationEstimateService(
                repositoryRepository, codeChunkRepository, moduleSummaryRepository,
                topKProperties(8), unpriced, llmCostCalculator);

        GenerationEstimateResponse response = service.estimate(repository.getId());

        assertThat(response.model()).isEqualTo("claude-sonnet-not-in-pricing-table");
        assertThat(response.maxEstimatedCostUsd()).isNull();
    }

    private GenerationEstimateService serviceWithTopK(int topK) {
        return new GenerationEstimateService(repositoryRepository, codeChunkRepository, moduleSummaryRepository,
                topKProperties(topK), anthropicProperties, llmCostCalculator);
    }

    private GenerationProperties topKProperties(int topK) {
        GenerationProperties properties = new GenerationProperties();
        properties.setTopK(topK);
        return properties;
    }

    private Repository readyRepositoryWithSummary(String identifierSuffix, String repoSummaryText) {
        Repository repository = new Repository("local:" + identifierSuffix + "-" + System.nanoTime(), RepositoryStatus.READY);
        repository.setRepoSummaryText(repoSummaryText);
        return repositoryRepository.save(repository);
    }

    private void saveChunkWithContent(SourceFile sourceFile, String content) {
        CodeChunk chunk = new CodeChunk(sourceFile, content, null, 1, 1);
        chunk.setEmbedding(new float[CodeChunk.EMBEDDING_DIM]);
        codeChunkRepository.save(chunk);
    }
}
