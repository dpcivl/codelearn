package com.codelearn.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;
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

        if (response == null || response.content() == null || response.content().isEmpty()) {
            throw new IllegalStateException("Anthropic API returned no content for file: " + path);
        }
        String summaryText = response.content().get(0).text().strip();
        Integer inputTokens = response.usage() != null ? response.usage().inputTokens() : null;
        Integer outputTokens = response.usage() != null ? response.usage().outputTokens() : null;
        return new SummaryResult(summaryText, response.model(), inputTokens, outputTokens);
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
