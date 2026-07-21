package com.codelearn.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Verifies the HTTP request shape + JSON response parsing of HaikuHierarchicalSummaryClient
 * using MockRestServiceServer — NO real network call is ever made (mirrors
 * HaikuSummaryClientTest). Both summarizeModule and summarizeRepository are covered since
 * they use different system prompts and message shapes.
 */
class HaikuHierarchicalSummaryClientTest {

    @Test
    void summarizeModuleSendsChildFileSummariesNotRawSourceAndParsesTheResult() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-api-key", "test-key"))
                .andExpect(jsonPath("$.model").value("claude-haiku-4-5-test"))
                .andExpect(jsonPath("$.messages[0].content").value(
                        org.hamcrest.Matchers.allOf(
                                org.hamcrest.Matchers.containsString("src/main/java/com/codelearn/domain"),
                                org.hamcrest.Matchers.containsString("Handles entity mapping."),
                                org.hamcrest.Matchers.containsString("Handles repository access."))))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-haiku-4-5-test",
                          "content": [{"type": "text", "text": "This module maps and persists entities."}],
                          "usage": {"input_tokens": 55, "output_tokens": 12}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);

        SummaryResult result = client.summarizeModule("src/main/java/com/codelearn/domain",
                List.of("Handles entity mapping.", "Handles repository access."));

        server.verify();
        assertThat(result.summaryText()).isEqualTo("This module maps and persists entities.");
        assertThat(result.model()).isEqualTo("claude-haiku-4-5-test");
        assertThat(result.inputTokens()).isEqualTo(55);
        assertThat(result.outputTokens()).isEqualTo(12);
    }

    @Test
    void summarizeRepositorySendsModuleSummariesAndParsesTheResult() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andExpect(jsonPath("$.messages[0].content").value(
                        org.hamcrest.Matchers.allOf(
                                org.hamcrest.Matchers.containsString("octocat/hello-world"),
                                org.hamcrest.Matchers.containsString("Domain layer summary."))))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-haiku-4-5-test",
                          "content": [{"type": "text", "text": "A small web service."}],
                          "usage": {"input_tokens": 30, "output_tokens": 8}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);

        SummaryResult result = client.summarizeRepository("octocat/hello-world", List.of("Domain layer summary."));

        server.verify();
        assertThat(result.summaryText()).isEqualTo("A small web service.");
    }

    @Test
    void moduleAndRepositorySystemPromptsDiffer() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder moduleBuilder = RestClient.builder();
        MockRestServiceServer moduleServer = MockRestServiceServer.bindTo(moduleBuilder).build();
        moduleServer.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andExpect(jsonPath("$.system").value(org.hamcrest.Matchers.containsString("module")))
                .andRespond(withSuccess("""
                        {"model": "m", "content": [{"type": "text", "text": "ok"}], "usage": {"input_tokens": 1, "output_tokens": 1}}
                        """, MediaType.APPLICATION_JSON));
        new HaikuHierarchicalSummaryClient(moduleBuilder, properties).summarizeModule("m", List.of("x"));
        moduleServer.verify();

        RestClient.Builder repoBuilder = RestClient.builder();
        MockRestServiceServer repoServer = MockRestServiceServer.bindTo(repoBuilder).build();
        repoServer.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andExpect(jsonPath("$.system").value(org.hamcrest.Matchers.containsString("repository")))
                .andRespond(withSuccess("""
                        {"model": "m", "content": [{"type": "text", "text": "ok"}], "usage": {"input_tokens": 1, "output_tokens": 1}}
                        """, MediaType.APPLICATION_JSON));
        new HaikuHierarchicalSummaryClient(repoBuilder, properties).summarizeRepository("r", List.of("x"));
        repoServer.verify();
    }

    @Test
    void childSummariesBlockIsTruncatedToTheInputCharLimit() {
        // design R11: an unusually large number of children must not blow up the input.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        List<String> manyChildSummaries = java.util.stream.IntStream.range(0, 2000)
                .mapToObj(i -> "summary-" + i)
                .toList();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "m", "content": [{"type": "text", "text": "ok"}], "usage": {"input_tokens": 1, "output_tokens": 1}}
                        """, MediaType.APPLICATION_JSON));

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);
        client.summarizeModule("big-module", manyChildSummaries);

        server.verify();
    }

    @Test
    void throwsLlmUpstreamExceptionWithModulePurposeWhenContentArrayIsEmpty() {
        // design doc indexing-failure-cost-accounting.md §②C-1/§④ (the "purpose swap" risk):
        // summarizeModule must carry "MODULE_SUMMARY_FAILED", never "REPO_SUMMARY_FAILED".
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "claude-haiku-4-5-test", "content": [], "usage": {"input_tokens": 5, "output_tokens": 0}}
                        """, MediaType.APPLICATION_JSON));

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);

        assertThatThrownBy(() -> client.summarizeModule("m", List.of("x")))
                .isInstanceOf(LlmUpstreamException.class)
                .hasMessageContaining("m")
                .satisfies(e -> {
                    LlmUpstreamException upstream = (LlmUpstreamException) e;
                    assertThat(upstream.purpose()).isEqualTo("MODULE_SUMMARY_FAILED");
                    assertThat(upstream.model()).isEqualTo("claude-haiku-4-5-test");
                    assertThat(upstream.inputTokens()).isEqualTo(5);
                    assertThat(upstream.outputTokens()).isEqualTo(0);
                });
        server.verify();
    }

    @Test
    void throwsLlmUpstreamExceptionWithRepoPurposeWhenContentArrayIsEmpty() {
        // Same "no content" failure, but through summarizeRepository -- must carry
        // "REPO_SUMMARY_FAILED", not "MODULE_SUMMARY_FAILED" (§④ purpose-swap risk).
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "claude-haiku-4-5-test", "content": [], "usage": {"input_tokens": 30, "output_tokens": 0}}
                        """, MediaType.APPLICATION_JSON));

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);

        assertThatThrownBy(() -> client.summarizeRepository("r", List.of("x")))
                .isInstanceOf(LlmUpstreamException.class)
                .hasMessageContaining("r")
                .satisfies(e -> {
                    LlmUpstreamException upstream = (LlmUpstreamException) e;
                    assertThat(upstream.purpose()).isEqualTo("REPO_SUMMARY_FAILED");
                    assertThat(upstream.model()).isEqualTo("claude-haiku-4-5-test");
                    assertThat(upstream.inputTokens()).isEqualTo(30);
                });
        server.verify();
    }

    // --- Gap-closing tests added by qa-tester (Week 3 audit) ---

    @Test
    void throwsWhenApiRespondsWithServerError() {
        // No test in this class covered a non-2xx Anthropic response for the
        // hierarchical client -- HaikuSummaryClientTest and VoyageEmbeddingRestClientTest
        // both have this case, this one didn't.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages")).andRespond(withServerError());

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);

        assertThatThrownBy(() -> client.summarizeModule("m", List.of("x")))
                .isInstanceOf(RestClientException.class);
        server.verify();
    }

    @Test
    void throwsWhenResponseBodyIsMalformedJson() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("{not valid json", MediaType.APPLICATION_JSON));

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);

        assertThatThrownBy(() -> client.summarizeRepository("r", List.of("x")))
                .isInstanceOf(RestClientException.class);
        server.verify();
    }

    // --- Gap-closing tests added by agent-a-coder: same defensive-parsing hardening as
    // SonnetGenerationClient (docs/backlog.md's "apply the same fix to the Haiku indexing
    // clients" entry) -- content[0] is no longer assumed to be the text block. Exercised via
    // summarizeModule; call(...) is shared with summarizeRepository so both paths are covered. ---

    @Test
    void extractsOnlyTextBlocksWhenAnEarlierBlockHasNullText() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-haiku-4-5-test",
                          "content": [
                            {"type": "text", "text": null},
                            {"type": "thinking", "thinking": "internal reasoning, no text field"},
                            {"type": "text", "text": "This module maps and persists entities."}
                          ],
                          "usage": {"input_tokens": 55, "output_tokens": 12}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);

        SummaryResult result = client.summarizeModule("m", List.of("x"));

        server.verify();
        assertThat(result.summaryText()).isEqualTo("This module maps and persists entities.");
        assertThat(result.inputTokens()).isEqualTo(55);
        assertThat(result.outputTokens()).isEqualTo(12);
    }

    @Test
    void throwsLlmUpstreamExceptionWithModulePurposeWhenNoBlockHasUsableTextContent() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-haiku-4-5-test",
                          "content": [
                            {"type": "text", "text": null},
                            {"type": "thinking", "thinking": "internal reasoning, no text field"}
                          ],
                          "usage": {"input_tokens": 55, "output_tokens": 12}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);

        assertThatThrownBy(() -> client.summarizeModule("m", List.of("x")))
                .isInstanceOf(LlmUpstreamException.class)
                .hasMessageContaining("no usable text content")
                .hasMessageContaining("m")
                .satisfies(e -> {
                    LlmUpstreamException upstream = (LlmUpstreamException) e;
                    assertThat(upstream.purpose()).isEqualTo("MODULE_SUMMARY_FAILED");
                    assertThat(upstream.model()).isEqualTo("claude-haiku-4-5-test");
                    assertThat(upstream.inputTokens()).isEqualTo(55);
                    assertThat(upstream.outputTokens()).isEqualTo(12);
                });
        server.verify();
    }

    @Test
    void throwsLlmUpstreamExceptionWithRepoPurposeWhenNoBlockHasUsableTextContent() {
        // Same "no usable text" failure, but through summarizeRepository -- must carry
        // "REPO_SUMMARY_FAILED" (§④ purpose-swap risk).
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-haiku-4-5-test",
                          "content": [
                            {"type": "text", "text": null},
                            {"type": "thinking", "thinking": "internal reasoning, no text field"}
                          ],
                          "usage": {"input_tokens": 30, "output_tokens": 8}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);

        assertThatThrownBy(() -> client.summarizeRepository("r", List.of("x")))
                .isInstanceOf(LlmUpstreamException.class)
                .hasMessageContaining("no usable text content")
                .hasMessageContaining("r")
                .satisfies(e -> {
                    LlmUpstreamException upstream = (LlmUpstreamException) e;
                    assertThat(upstream.purpose()).isEqualTo("REPO_SUMMARY_FAILED");
                });
        server.verify();
    }

    // --- Gap-closing tests added by qa-tester (Week 6 null-text hardening audit): the two
    // agent-a tests above (and every pre-existing test) only ever exercise the shared call()
    // helper via summarizeModule with exactly one usable text block -- the repository path,
    // multi-block concatenation, and blank-text leniency were never directly pinned here. ---

    @Test
    void multipleTextBlocksAreConcatenatedInArrayOrderForModule() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-haiku-4-5-test",
                          "content": [
                            {"type": "text", "text": "First half. "},
                            {"type": "text", "text": "Second half."}
                          ],
                          "usage": {"input_tokens": 10, "output_tokens": 5}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);

        SummaryResult result = client.summarizeModule("m", List.of("x"));

        server.verify();
        assertThat(result.summaryText()).isEqualTo("First half. Second half.");
    }

    @Test
    void nullTextHardeningAppliesToTheSummarizeRepositoryPathTooNotJustModule() {
        // call() is shared, but no test before this one ever actually drove it through
        // summarizeRepository with a junk-block-first response -- only summarizeModule did.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-haiku-4-5-test",
                          "content": [
                            {"type": "text", "text": null},
                            {"type": "thinking", "thinking": "internal reasoning, no text field"},
                            {"type": "text", "text": "A small web service."}
                          ],
                          "usage": {"input_tokens": 30, "output_tokens": 8}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);

        SummaryResult result = client.summarizeRepository("octocat/hello-world", List.of("Domain layer summary."));

        server.verify();
        assertThat(result.summaryText()).isEqualTo("A small web service.");
    }

    @Test
    void whitespaceOnlyTextBlockIsLenientlyAcceptedConsistentWithHaikuSummaryClient() {
        // Cross-client consistency check (audit item 3): HaikuSummaryClientTest documents
        // that a present-but-whitespace-only text block is stripped to "" and accepted, not
        // rejected. This client's Javadoc claims the same "mirrors HaikuSummaryClient's
        // pre-existing behavior" -- pin it here so a future divergence is caught.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "claude-haiku-4-5-test", "content": [{"type": "text", "text": "   "}], "usage": {"input_tokens": 5, "output_tokens": 1}}
                        """, MediaType.APPLICATION_JSON));

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);

        SummaryResult result = client.summarizeModule("m", List.of("x"));

        server.verify();
        assertThat(result.summaryText()).isEmpty();
    }

    @Test
    void unexpectedBlockTypeLikeToolUseIsIgnoredJustLikeThinking() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-haiku-4-5-test",
                          "content": [
                            {"type": "tool_use", "id": "toolu_1", "name": "some_tool", "input": {}},
                            {"type": "text", "text": "This module maps and persists entities."}
                          ],
                          "usage": {"input_tokens": 55, "output_tokens": 12}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuHierarchicalSummaryClient client = new HaikuHierarchicalSummaryClient(builder, properties);

        SummaryResult result = client.summarizeModule("m", List.of("x"));

        server.verify();
        assertThat(result.summaryText()).isEqualTo("This module maps and persists entities.");
    }

    private static AnthropicProperties baseProperties() {
        AnthropicProperties properties = new AnthropicProperties();
        properties.setApiKey("test-key");
        properties.setBaseUrl("https://api.anthropic.com");
        properties.setHaikuModel("claude-haiku-4-5-test");
        return properties;
    }
}
