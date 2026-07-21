package com.codelearn.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Calls the Claude API's /v1/messages endpoint with a Haiku model to extract a short list of
 * "feature/topic" candidates from a repository's already-generated repo + module summaries
 * (design doc week6-feature-sections.md §②A/§②B) — never raw source (CLAUDE.md §4). Sibling
 * to {@link HaikuHierarchicalSummaryClient}, not a reuse of it: the response shape here is a
 * structured JSON array embedded in the text content, not free-form prose, so the parsing
 * step is genuinely different (design's "rule of three" call for HTTP-plumbing dedup applies
 * the same way it did for {@link HaikuSummaryClient} vs. {@link HaikuHierarchicalSummaryClient}
 * — revisit only if a third structurally-similar caller appears).
 */
@Component
public class HaikuFeatureExtractionClient implements FeatureExtractionClient {

    private static final Logger log = LoggerFactory.getLogger(HaikuFeatureExtractionClient.class);

    /**
     * Input-size cap on the joined module-summaries block, same order of magnitude as
     * {@link HaikuHierarchicalSummaryClient#HIERARCHICAL_INPUT_CHAR_LIMIT} (design §②A) —
     * insurance against a repository with an unusually large number of modules.
     */
    static final int FEATURE_EXTRACTION_INPUT_CHAR_LIMIT = 6000;

    /** Hard cap on the number of features persisted, mirrors the prompt's own instruction
     * (design §②B) — defends against the model ignoring that instruction. */
    static final int MAX_FEATURES = 12;

    static final int LABEL_MAX_LENGTH = 200;
    static final int DESCRIPTION_MAX_LENGTH = 500;

    /** design doc indexing-failure-cost-accounting.md §②B/§②C — only call site. */
    private static final String FAILURE_PURPOSE = "FEATURE_EXTRACTION_FAILED";

    /**
     * Deliberately NOT {@link AnthropicProperties#getMaxTokens()} (300 — sized for a 2-4
     * sentence prose file summary): a JSON array of up to {@value #MAX_FEATURES} label +
     * description entries needs more headroom, and a truncated JSON array is a parse failure
     * that would defeat the whole feature. Still small relative to
     * {@link AnthropicProperties#getSonnetMaxTokens()} (2000, for a full learning-material
     * generation) — this is a local constant, not a new configurable property, since design
     * §②H's "no new model configuration" is about the model id/base-url, not this cap.
     */
    private static final int MAX_TOKENS = 1024;

    private static final String SYSTEM_PROMPT = """
            You read a summary of an entire code repository and a list of its module \
            summaries, and extract a list of distinct features or topics a developer \
            could learn about from this codebase (for example "user authentication", \
            "webhook processing", "repository indexing pipeline"). Base every entry \
            strictly on what is actually described below -- never invent a feature that \
            is not mentioned. Return AT MOST 12 entries, and only as many as are \
            naturally distinct for this codebase's actual size and scope. Respond with \
            ONLY a raw JSON array in this exact shape, no markdown code fences, no \
            explanation text: [{"label": "short technical label", "description": \
            "one-sentence description"}, ...]""";

    private final RestClient restClient;
    private final AnthropicProperties properties;
    private final ObjectMapper objectMapper;

    /**
     * Reuses the same qualified Anthropic {@code RestClient.Builder} (connect/read timeouts,
     * retry interceptor) as {@link HaikuSummaryClient}/{@link HaikuHierarchicalSummaryClient}
     * — see {@link LlmRestClientConfig}'s Javadoc for why this constructor deliberately does
     * not call {@code .requestFactory(...)} itself.
     */
    public HaikuFeatureExtractionClient(
            @Qualifier(LlmRestClientConfig.ANTHROPIC_REST_CLIENT_BUILDER) RestClient.Builder restClientBuilder,
            AnthropicProperties properties,
            ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.restClient = restClientBuilder
                .baseUrl(properties.getBaseUrl())
                .defaultHeader("x-api-key", properties.getApiKey())
                .defaultHeader("anthropic-version", "2023-06-01")
                .build();
    }

    @Override
    public FeatureExtractionResult extractFeatures(String repositoryIdentifier, String repoSummaryText,
                                                     List<String> moduleSummaryTexts) {
        String userMessage = "Repository: " + repositoryIdentifier + "\n\n"
                + "Repository summary:\n" + nullToEmpty(repoSummaryText) + "\n\n"
                + "Module summaries:\n" + buildModuleSummariesBlock(moduleSummaryTexts);

        Map<String, Object> requestBody = Map.of(
                "model", properties.getHaikuModel(),
                "max_tokens", MAX_TOKENS,
                "temperature", properties.getTemperature(),
                "system", SYSTEM_PROMPT,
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
                    "Anthropic API returned no content for: " + repositoryIdentifier,
                    FAILURE_PURPOSE, responseModel, inputTokens, outputTokens);
        }
        // Defensive parsing (same fix as SonnetGenerationClient, found in production there):
        // `content` is not guaranteed to contain only plain-text blocks (e.g. a "thinking"
        // block ahead of the final text block), so filter to type=="text" && text!=null
        // before concatenating, preserving array order, instead of assuming block [0] is text.
        // Unlike parseFeatures' own JSON-parse failures below (deliberately non-fatal, see its
        // Javadoc), a total absence of usable text is treated the same as "no content" above:
        // there is nothing to even attempt parsing, so it throws rather than returning empty.
        // Emptiness is checked on the filtered block list (not the joined-and-stripped string),
        // matching the other two Haiku clients: a whitespace-only text block still reaches
        // parseFeatures (which already treats "no JSON array found" as non-fatal empty list).
        List<ContentBlock> textBlocks = response.content().stream()
                .filter(block -> "text".equals(block.type()) && block.text() != null)
                .toList();
        if (textBlocks.isEmpty()) {
            throw new LlmUpstreamException(
                    "Anthropic API returned no usable text content for: " + repositoryIdentifier + " (content had "
                            + response.content().size() + " block(s), none of type \"text\" with non-null text)",
                    FAILURE_PURPOSE, responseModel, inputTokens, outputTokens);
        }
        String rawText = textBlocks.stream()
                .map(ContentBlock::text)
                .collect(Collectors.joining())
                .strip();

        List<ExtractedFeature> features = parseFeatures(rawText, repositoryIdentifier);
        return new FeatureExtractionResult(features, responseModel, inputTokens, outputTokens);
    }

    /**
     * Never throws — a malformed/unparseable response is a normal "no features this time"
     * outcome (design §②B), not a pipeline failure. The HTTP call having already succeeded
     * (we have a response + token usage at this point) is exactly why the caller can still
     * log the {@code llm_call_log} row even when this returns an empty list.
     */
    private List<ExtractedFeature> parseFeatures(String rawText, String contextLabel) {
        String jsonArray = extractJsonArray(rawText);
        if (jsonArray == null) {
            log.warn("Feature extraction response for '{}' did not contain a JSON array; skipping", contextLabel);
            return List.of();
        }
        try {
            RawFeature[] parsed = objectMapper.readValue(jsonArray, RawFeature[].class);
            List<ExtractedFeature> features = new ArrayList<>();
            for (RawFeature raw : parsed) {
                if (raw.label() == null || raw.label().isBlank()) {
                    continue;
                }
                features.add(new ExtractedFeature(
                        truncate(raw.label(), LABEL_MAX_LENGTH),
                        raw.description() == null ? null : truncate(raw.description(), DESCRIPTION_MAX_LENGTH)));
                if (features.size() == MAX_FEATURES) {
                    break;
                }
            }
            return features;
        } catch (Exception parseFailure) {
            log.warn("Failed to parse feature extraction response for '{}'; skipping", contextLabel, parseFailure);
            return List.of();
        }
    }

    /**
     * Haiku sometimes wraps its JSON in a ```json ... ``` code fence despite the system
     * prompt's instruction not to (common real-world behavior, same rationale as
     * {@code HaikuHierarchicalSummaryClient}'s markdown-suppression instruction) — this strips
     * anything before the first {@code [} and after the last {@code ]} rather than requiring
     * an exact match. Returns {@code null} (not throw) when no bracket pair is found at all.
     */
    private static String extractJsonArray(String rawText) {
        int start = rawText.indexOf('[');
        int end = rawText.lastIndexOf(']');
        if (start < 0 || end < start) {
            return null;
        }
        return rawText.substring(start, end + 1);
    }

    private static String buildModuleSummariesBlock(List<String> moduleSummaryTexts) {
        StringBuilder builder = new StringBuilder();
        for (String summary : moduleSummaryTexts) {
            builder.append("- ").append(summary).append('\n');
        }
        String joined = builder.toString();
        return joined.length() > FEATURE_EXTRACTION_INPUT_CHAR_LIMIT
                ? joined.substring(0, FEATURE_EXTRACTION_INPUT_CHAR_LIMIT)
                : joined;
    }

    private static String truncate(String value, int maxLength) {
        return value.length() > maxLength ? value.substring(0, maxLength) : value;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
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

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record RawFeature(String label, String description) {
    }
}
