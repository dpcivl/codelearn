package com.codelearn.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Calls the Claude API's /v1/messages endpoint with a Haiku model to produce module- and
 * repository-level summaries from their children's summaries (never raw source — design
 * §2.e). Deliberately does not share a low-level client with {@link HaikuSummaryClient}:
 * the HTTP plumbing (request/response shape) is nearly identical, causing a small amount
 * of duplication, but with only two call sites in the project extracting a shared
 * low-level client now would be premature (design §2.e "rule of three") — revisit if a
 * third caller appears.
 */
@Component
public class HaikuHierarchicalSummaryClient implements HierarchicalSummaryClient {

    /**
     * Input-size cap on the joined child-summaries block (design R11), same order of
     * magnitude as {@code IndexingService.SUMMARY_INPUT_CHAR_LIMIT}. Child summaries are
     * themselves already Haiku-generated (a few hundred tokens each at most), so this is
     * insurance against a module/repo with an unusually large number of children rather
     * than the primary cost defense (that is the hierarchy itself: never re-feeding raw
     * source, per CLAUDE.md §4).
     */
    static final int HIERARCHICAL_INPUT_CHAR_LIMIT = 6000;

    /** design doc indexing-failure-cost-accounting.md §②C — {@link #call} is shared by both
     * {@link #summarizeModule}/{@link #summarizeRepository}, so each call site passes its own
     * purpose constant rather than {@code call} guessing which layer it is summarizing. */
    private static final String MODULE_FAILURE_PURPOSE = "MODULE_SUMMARY_FAILED";
    private static final String REPO_FAILURE_PURPOSE = "REPO_SUMMARY_FAILED";

    private static final String MODULE_SYSTEM_PROMPT = """
            You read a list of short summaries of the files inside one module (a source \
            code directory) and write a concise technical summary of the module's overall \
            role, in 2-4 sentences. Describe what the module is responsible for, not \
            implementation detail. Do not include markdown formatting.""";

    private static final String REPOSITORY_SYSTEM_PROMPT = """
            You read a list of short summaries of the modules inside one code repository \
            and write a concise technical summary of the repository's overall purpose and \
            structure, in 3-5 sentences. Do not include markdown formatting.""";

    private final RestClient restClient;
    private final AnthropicProperties properties;

    /**
     * Connect/read timeouts are applied upstream by {@link LlmRestClientConfig}'s
     * {@code anthropicRestClientBuilder} bean (this client talks to the same Anthropic API
     * as {@link HaikuSummaryClient}, so it reuses that qualified builder/properties rather
     * than needing its own) — see that class's Javadoc for why this constructor
     * deliberately does not call {@code .requestFactory(...)} itself.
     */
    public HaikuHierarchicalSummaryClient(
            @Qualifier(LlmRestClientConfig.ANTHROPIC_REST_CLIENT_BUILDER) RestClient.Builder restClientBuilder,
            AnthropicProperties properties) {
        this.properties = properties;
        this.restClient = restClientBuilder
                .baseUrl(properties.getBaseUrl())
                .defaultHeader("x-api-key", properties.getApiKey())
                .defaultHeader("anthropic-version", "2023-06-01")
                .build();
    }

    @Override
    public SummaryResult summarizeModule(String modulePath, List<String> childSummaries) {
        String label = modulePath.isEmpty() ? "(repository root)" : modulePath;
        String userMessage = "Module path: " + label + "\n\n"
                + "File summaries:\n" + buildChildSummariesBlock(childSummaries);
        return call(MODULE_SYSTEM_PROMPT, userMessage, label, MODULE_FAILURE_PURPOSE);
    }

    @Override
    public SummaryResult summarizeRepository(String repositoryIdentifier, List<String> moduleSummaries) {
        String userMessage = "Repository: " + repositoryIdentifier + "\n\n"
                + "Module summaries:\n" + buildChildSummariesBlock(moduleSummaries);
        return call(REPOSITORY_SYSTEM_PROMPT, userMessage, repositoryIdentifier, REPO_FAILURE_PURPOSE);
    }

    private SummaryResult call(String systemPrompt, String userMessage, String contextLabel, String failurePurpose) {
        Map<String, Object> requestBody = Map.of(
                "model", properties.getHaikuModel(),
                "max_tokens", properties.getMaxTokens(),
                "temperature", properties.getTemperature(),
                "system", systemPrompt,
                "messages", List.of(Map.of("role", "user", "content", userMessage)));

        AnthropicMessageResponse response = restClient.post()
                .uri("/v1/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .body(requestBody)
                .retrieve()
                .body(AnthropicMessageResponse.class);

        // Usage is extracted BEFORE either content-validity check below (design doc
        // indexing-failure-cost-accounting.md §②C, same pattern as SonnetGenerationClient
        // #generate): the Anthropic call has already succeeded and consumed billed tokens by
        // this point regardless of what `content` turns out to hold, so both failure throws
        // below can carry whatever usage is actually known (null-safe if response itself is
        // null) instead of discarding it.
        String responseModel = response != null ? response.model() : null;
        Integer inputTokens = response != null && response.usage() != null ? response.usage().inputTokens() : null;
        Integer outputTokens = response != null && response.usage() != null ? response.usage().outputTokens() : null;

        if (response == null || response.content() == null || response.content().isEmpty()) {
            throw new LlmUpstreamException(
                    "Anthropic API returned no content for: " + contextLabel,
                    failurePurpose, responseModel, inputTokens, outputTokens);
        }
        // Defensive parsing (same fix as SonnetGenerationClient, found in production there):
        // `content` is not guaranteed to contain only plain-text blocks (e.g. a "thinking"
        // block ahead of the final text block), so filter to type=="text" && text!=null
        // before concatenating, preserving array order, instead of assuming block [0] is text.
        // Emptiness is checked on the filtered block list, not the joined-and-stripped
        // string, so a present-but-whitespace-only text block stays lenient (mirrors
        // HaikuSummaryClient's pre-existing behavior) rather than starting to throw here.
        List<ContentBlock> textBlocks = response.content().stream()
                .filter(block -> "text".equals(block.type()) && block.text() != null)
                .toList();
        if (textBlocks.isEmpty()) {
            throw new LlmUpstreamException(
                    "Anthropic API returned no usable text content for: " + contextLabel + " (content had "
                            + response.content().size() + " block(s), none of type \"text\" with non-null text)",
                    failurePurpose, responseModel, inputTokens, outputTokens);
        }
        String summaryText = textBlocks.stream()
                .map(ContentBlock::text)
                .collect(Collectors.joining())
                .strip();
        return new SummaryResult(summaryText, responseModel, inputTokens, outputTokens);
    }

    private static String buildChildSummariesBlock(List<String> summaries) {
        StringBuilder builder = new StringBuilder();
        for (String summary : summaries) {
            builder.append("- ").append(summary).append('\n');
        }
        String joined = builder.toString();
        return joined.length() > HIERARCHICAL_INPUT_CHAR_LIMIT
                ? joined.substring(0, HIERARCHICAL_INPUT_CHAR_LIMIT)
                : joined;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record AnthropicMessageResponse(String model, List<ContentBlock> content, Usage usage) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ContentBlock(String type, String text) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Usage(
            @JsonProperty("input_tokens") Integer inputTokens,
            @JsonProperty("output_tokens") Integer outputTokens) {
    }
}
