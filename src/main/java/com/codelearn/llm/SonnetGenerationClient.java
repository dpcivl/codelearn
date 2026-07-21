package com.codelearn.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Calls the Claude API's /v1/messages endpoint with a Sonnet model to generate a full
 * learning material from an already-assembled RAG prompt (design doc
 * week4-generation-async.md §2.a/§2.b). This is the project's third external LLM vendor
 * call site and its first Sonnet call — the most expensive model of the three, called
 * exactly once per generation request (never per-file/per-module like Haiku).
 *
 * <p>Uses Spring's {@code RestClient} (same rationale as {@link HaikuSummaryClient}/
 * {@link HaikuHierarchicalSummaryClient}: a single-endpoint POST does not need the
 * Anthropic SDK's retry/streaming features). Deliberately does not share a low-level
 * client with the Haiku classes despite the near-identical request/response shape (same
 * "rule of three" duplication call already made for {@code HaikuHierarchicalSummaryClient}
 * — three call sites still does not justify an extraction).
 *
 * <p><b>Prompt caching (Week 4c, design §2.e):</b> the {@code cacheableContext} parameter
 * of {@link #generate} is sent as its own content block in the user message, carrying
 * Anthropic's {@code cache_control: {"type": "ephemeral"}} field — the only cache
 * breakpoint in this request (design deliberately keeps it to one). {@code userMessage}
 * is a second, uncached content block appended right after it, so the cacheable block
 * stays a stable prefix of the message (required for Anthropic's prefix-based cache
 * matching to have any effect). Anthropic manages cache validity by content hash on its
 * side — this client does not need to track cache keys or invalidation itself.
 */
@Component
public class SonnetGenerationClient implements GenerationClient {

    private final RestClient restClient;
    private final AnthropicProperties properties;

    /**
     * Connect/read timeouts are applied upstream by {@link LlmRestClientConfig}'s
     * {@code sonnetRestClientBuilder} bean (its own, longer-than-Haiku read timeout — see
     * that class's Javadoc) — hence the {@code @Qualifier} here. This constructor
     * deliberately does not call {@code .requestFactory(...)} itself, so tests that build
     * a {@code RestClient.Builder} by hand (outside the Spring context) and bind
     * {@code MockRestServiceServer} to it are unaffected.
     */
    public SonnetGenerationClient(
            @Qualifier(LlmRestClientConfig.SONNET_REST_CLIENT_BUILDER) RestClient.Builder restClientBuilder,
            AnthropicProperties properties) {
        this.properties = properties;
        this.restClient = restClientBuilder
                .baseUrl(properties.getBaseUrl())
                .defaultHeader("x-api-key", properties.getApiKey())
                .defaultHeader("anthropic-version", "2023-06-01")
                .build();
    }

    @Override
    public GenerationResult generate(String systemPrompt, String cacheableContext, String userMessage) {
        List<Map<String, Object>> contentBlocks = new ArrayList<>();
        contentBlocks.add(Map.of(
                "type", "text",
                "text", cacheableContext,
                "cache_control", Map.of("type", "ephemeral")));
        contentBlocks.add(Map.of("type", "text", "text", userMessage));

        // NOTE: `temperature` is intentionally NOT sent — claude-sonnet-5 rejects it
        // ("`temperature` is deprecated for this model", 400), confirmed against the real
        // API during Week 5 validation. Haiku (summary/hierarchical) still accepts it.
        Map<String, Object> requestBody = Map.of(
                "model", properties.getSonnetModel(),
                "max_tokens", properties.getSonnetMaxTokens(),
                "system", systemPrompt,
                "messages", List.of(Map.of("role", "user", "content", contentBlocks)));

        AnthropicMessageResponse response = restClient.post()
                .uri("/v1/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .body(requestBody)
                .retrieve()
                .body(AnthropicMessageResponse.class);

        // Usage is extracted BEFORE either content-validity check below (design doc
        // generation-failure-handling.md §②C-1): the Anthropic call has already succeeded
        // and consumed billed tokens by this point regardless of what `content` turns out
        // to hold, so both failure throws below can carry whatever usage is actually known
        // (null-safe if response itself is null) instead of discarding it.
        String responseModel = response != null ? response.model() : null;
        Integer inputTokens = response != null && response.usage() != null ? response.usage().inputTokens() : null;
        Integer outputTokens = response != null && response.usage() != null ? response.usage().outputTokens() : null;

        if (response == null || response.content() == null || response.content().isEmpty()) {
            throw new LlmUpstreamException(
                    "Anthropic API returned no content for a generation request",
                    "GENERATION_FAILED", responseModel, inputTokens, outputTokens);
        }
        // Defensive parsing (found in production: a real claude-sonnet-5 response mixed a
        // non-"text" and/or null-text block into `content`, and the old code blindly
        // assumed block [0] was text and NPE'd on `.strip()`). Anthropic's `content` array
        // is not guaranteed to contain only plain-text blocks (e.g. it may include a
        // "thinking" block ahead of the final text block) -- so every block is filtered by
        // type=="text" AND text!=null before concatenating, preserving array order.
        String content = response.content().stream()
                .filter(block -> "text".equals(block.type()) && block.text() != null)
                .map(ContentBlock::text)
                .collect(Collectors.joining())
                .strip();
        if (content.isBlank()) {
            throw new LlmUpstreamException(
                    "Anthropic API returned no usable text content for a generation request (content had "
                            + response.content().size() + " block(s), none of type \"text\" with non-null text)",
                    "GENERATION_FAILED", responseModel, inputTokens, outputTokens);
        }
        return new GenerationResult(content, responseModel, inputTokens, outputTokens);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record AnthropicMessageResponse(String model, List<ContentBlock> content, Usage usage) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record ContentBlock(String type, String text) {
    }

    /**
     * When a request uses {@code cache_control} (always true here), Anthropic's response
     * usage object can additionally carry {@code cache_creation_input_tokens}/
     * {@code cache_read_input_tokens}. Deliberately NOT parsed into a field here (still
     * ignored via {@code @JsonIgnoreProperties(ignoreUnknown = true)}, so their presence
     * never breaks parsing) — {@code llm_call_log} has no column to hold them separately
     * from {@code input_tokens}, and Anthropic's cache-write/cache-read pricing tiers
     * differ from the plain per-token input price {@link LlmCostCalculator} applies, so
     * folding them in naively would misrepresent cost rather than improve it. Deferred;
     * see docs/backlog.md's Week 4c entry for the schema-extension option if/when accurate
     * cache-aware cost accounting is needed.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Usage(
            @JsonProperty("input_tokens") Integer inputTokens,
            @JsonProperty("output_tokens") Integer outputTokens) {
    }
}
