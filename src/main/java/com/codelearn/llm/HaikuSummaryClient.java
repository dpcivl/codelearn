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
 * Calls the Claude API's /v1/messages endpoint with a Haiku model to produce a short
 * file summary. Uses Spring's RestClient (already on the classpath via
 * spring-boot-starter-web) rather than the Anthropic SDK — no new dependency, and the
 * single-endpoint use case in Week 2 does not need the SDK's retry/streaming/prompt-
 * caching features (those are deferred to Week 4).
 *
 * This is the project's first LLM call. Input is capped by the caller (truncated file
 * content) and output is capped via max_tokens — see design doc §2.d for the cost
 * rationale.
 */
@Component
public class HaikuSummaryClient implements SummarizationClient {

    /** design doc indexing-failure-cost-accounting.md §②B/§②C — only call site, so this
     * client needs a single constant (unlike {@link HaikuHierarchicalSummaryClient}, which
     * has two call sites sharing one method and needs a purpose per site). */
    private static final String FAILURE_PURPOSE = "FILE_SUMMARY_FAILED";

    private static final String SYSTEM_PROMPT = """
            You read a single source code file and write a concise technical summary of \
            its purpose and role, in 2-4 sentences. Describe what the file does, not how \
            (do not reproduce the code). Do not include markdown formatting.""";

    private final RestClient restClient;
    private final AnthropicProperties properties;

    /**
     * Connect/read timeouts (a basic hang-prevention safeguard, not a retry policy) are
     * applied to {@code restClientBuilder} upstream, by {@link LlmRestClientConfig}'s
     * {@code anthropicRestClientBuilder} bean — hence the {@code @Qualifier} here, so this
     * client is wired to the Anthropic-scoped builder and never accidentally picks up
     * another vendor's timeout (see that class's Javadoc for the full "why" and the bug it
     * replaces). This constructor deliberately does not call {@code .requestFactory(...)}
     * itself, so that tests which build a {@code RestClient.Builder} by hand (outside the
     * Spring context) and bind {@code MockRestServiceServer} to it are unaffected.
     */
    public HaikuSummaryClient(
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
    public SummaryResult summarizeFile(String path, String language, String truncatedContent) {
        Map<String, Object> requestBody = Map.of(
                "model", properties.getHaikuModel(),
                "max_tokens", properties.getMaxTokens(),
                "temperature", properties.getTemperature(),
                "system", SYSTEM_PROMPT,
                "messages", List.of(Map.of(
                        "role", "user",
                        "content", buildUserMessage(path, language, truncatedContent))));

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
                    "Anthropic API returned no content for file: " + path,
                    FAILURE_PURPOSE, responseModel, inputTokens, outputTokens);
        }
        // Defensive parsing (same fix as SonnetGenerationClient, found in production there):
        // `content` is not guaranteed to contain only plain-text blocks (e.g. a "thinking"
        // block ahead of the final text block), so filter to type=="text" && text!=null
        // before concatenating, preserving array order, instead of assuming block [0] is text.
        // Note: emptiness is checked on the *filtered block list*, not on the joined-and-
        // stripped string -- a present-but-whitespace-only text block is a distinct, already
        // lenient, pre-existing behavior (see HaikuSummaryClientTest
        // #whitespaceOnlySummaryTextIsStrippedToEmptyStringNotRejected) and must not start
        // throwing here.
        List<ContentBlock> textBlocks = response.content().stream()
                .filter(block -> "text".equals(block.type()) && block.text() != null)
                .toList();
        if (textBlocks.isEmpty()) {
            throw new LlmUpstreamException(
                    "Anthropic API returned no usable text content for file: " + path + " (content had "
                            + response.content().size() + " block(s), none of type \"text\" with non-null text)",
                    FAILURE_PURPOSE, responseModel, inputTokens, outputTokens);
        }
        String summaryText = textBlocks.stream()
                .map(ContentBlock::text)
                .collect(Collectors.joining())
                .strip();
        return new SummaryResult(summaryText, responseModel, inputTokens, outputTokens);
    }

    private String buildUserMessage(String path, String language, String truncatedContent) {
        return "File path: " + path + "\n"
                + "Language: " + (language != null ? language : "unknown") + "\n\n"
                + truncatedContent;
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
