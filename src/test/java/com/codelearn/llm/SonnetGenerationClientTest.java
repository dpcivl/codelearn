package com.codelearn.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Verifies the HTTP request shape + JSON response parsing of SonnetGenerationClient
 * using MockRestServiceServer — NO real network call is ever made, so this test spends
 * zero tokens and needs no ANTHROPIC_API_KEY (mirrors HaikuSummaryClientTest for the
 * project's third LLM vendor call site, design doc week4-generation-async.md §2.g).
 */
class SonnetGenerationClientTest {

    @Test
    void sendsExpectedRequestAndParsesContentPlusTokenUsage() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-api-key", "test-key"))
                .andExpect(header("anthropic-version", "2023-06-01"))
                .andExpect(jsonPath("$.model").value("claude-sonnet-5-test"))
                .andExpect(jsonPath("$.max_tokens").value(8000))
                .andExpect(jsonPath("$.system").value("system prompt"))
                // Two content blocks (design §2.e, Week 4c): [0] the cacheable repo-summary
                // block, carrying cache_control; [1] the rest of the prompt, uncached.
                .andExpect(jsonPath("$.messages[0].content[0].type").value("text"))
                .andExpect(jsonPath("$.messages[0].content[0].text").value("cacheable repo summary"))
                .andExpect(jsonPath("$.messages[0].content[0].cache_control.type").value("ephemeral"))
                .andExpect(jsonPath("$.messages[0].content[1].type").value("text"))
                .andExpect(jsonPath("$.messages[0].content[1].text").value("user message"))
                .andExpect(jsonPath("$.messages[0].content[1].cache_control").doesNotExist())
                .andRespond(withSuccess("""
                        {
                          "model": "claude-sonnet-5-test",
                          "content": [{"type": "text", "text": "Generated learning material text."}],
                          "usage": {"input_tokens": 4200, "output_tokens": 900}
                        }
                        """, MediaType.APPLICATION_JSON));

        SonnetGenerationClient client = new SonnetGenerationClient(builder, properties);

        GenerationResult result = client.generate("system prompt", "cacheable repo summary", "user message");

        server.verify();
        assertThat(result.content()).isEqualTo("Generated learning material text.");
        assertThat(result.model()).isEqualTo("claude-sonnet-5-test");
        assertThat(result.inputTokens()).isEqualTo(4200);
        assertThat(result.outputTokens()).isEqualTo(900);
    }

    @Test
    void requestBodyDoesNotSendTemperature() {
        // Regression test for the Week 5 real-API validation fix: claude-sonnet-5 rejects
        // `temperature` ("`temperature` is deprecated for this model", 400) -- confirmed
        // live against the real Anthropic API (docs/debugging/2026-07-21-first-real-validation.md).
        // Locks in SonnetGenerationClient.generate's deliberate omission of the field so a
        // future refactor (e.g. "unify with HaikuSummaryClient's request-building code")
        // can't silently re-add it and reintroduce the 400. Haiku clients still send
        // temperature (still accepted) and are unaffected by this test.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.model").value("claude-sonnet-5-test"))
                .andExpect(jsonPath("$.max_tokens").value(8000))
                .andExpect(jsonPath("$.system").value("system prompt"))
                .andExpect(jsonPath("$.messages").exists())
                .andExpect(jsonPath("$.messages[0].content[0].cache_control.type").value("ephemeral"))
                .andExpect(jsonPath("$.temperature").doesNotExist())
                .andRespond(withSuccess("""
                        {
                          "model": "claude-sonnet-5-test",
                          "content": [{"type": "text", "text": "text"}],
                          "usage": {"input_tokens": 10, "output_tokens": 5}
                        }
                        """, MediaType.APPLICATION_JSON));

        SonnetGenerationClient client = new SonnetGenerationClient(builder, properties);

        client.generate("system prompt", "cacheable repo summary", "user message");

        server.verify();
    }

    @Test
    void stillParsesANormalResponseWithCacheUsageFieldsPresentAndIgnored() {
        // Anthropic responses can additionally carry cache_creation_input_tokens/
        // cache_read_input_tokens once cache_control is used (design §2.e) -- verify the
        // response still parses (via @JsonIgnoreProperties(ignoreUnknown = true)) rather
        // than folding these into token accounting (deliberately deferred, see
        // SonnetGenerationClient.Usage's Javadoc).
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-sonnet-5-test",
                          "content": [{"type": "text", "text": "Generated text."}],
                          "usage": {
                            "input_tokens": 100, "output_tokens": 50,
                            "cache_creation_input_tokens": 4000, "cache_read_input_tokens": 0
                          }
                        }
                        """, MediaType.APPLICATION_JSON));

        SonnetGenerationClient client = new SonnetGenerationClient(builder, properties);

        GenerationResult result = client.generate("system", "cacheable", "user");

        server.verify();
        assertThat(result.content()).isEqualTo("Generated text.");
        assertThat(result.inputTokens()).isEqualTo(100);
        assertThat(result.outputTokens()).isEqualTo(50);
    }

    // --- Gap-closing test added by qa-tester (Week 4 audit) ---

    @Test
    void tokenCountsAreNullWhenTheResponseOmitsTheUsageObjectEntirely() {
        // The "usage() != null ? ... : null" branch was never exercised by any prior test
        // -- every existing stub includes a usage object. Anthropic's API contract always
        // sends one, but defensive null-handling code that no test ever runs is unverified
        // code, not verified code.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "claude-sonnet-5-test", "content": [{"type": "text", "text": "text"}]}
                        """, MediaType.APPLICATION_JSON));

        SonnetGenerationClient client = new SonnetGenerationClient(builder, properties);

        GenerationResult result = client.generate("system", "cacheable", "user");

        server.verify();
        assertThat(result.content()).isEqualTo("text");
        assertThat(result.inputTokens()).isNull();
        assertThat(result.outputTokens()).isNull();
    }

    @Test
    void throwsWhenApiRespondsWithServerError() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages")).andRespond(withServerError());

        SonnetGenerationClient client = new SonnetGenerationClient(builder, properties);

        assertThatThrownBy(() -> client.generate("system", "cacheable", "user"))
                .isInstanceOf(RestClientException.class);
        server.verify();
    }

    @Test
    void extractsOnlyTextBlocksWhenAnEarlierBlockHasNullText() {
        // Regression test for the production 500: a real claude-sonnet-5 response mixed a
        // block with type="text" but text=null (e.g. a streaming/redacted artifact) ahead
        // of the actual answer. The old code blindly took content[0].text().strip() and
        // NPE'd; the fix must skip blocks that aren't usable text and keep block order.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-sonnet-5-test",
                          "content": [
                            {"type": "text", "text": null},
                            {"type": "thinking", "thinking": "internal reasoning, no text field"},
                            {"type": "text", "text": "Generated learning material text."}
                          ],
                          "usage": {"input_tokens": 4200, "output_tokens": 900}
                        }
                        """, MediaType.APPLICATION_JSON));

        SonnetGenerationClient client = new SonnetGenerationClient(builder, properties);

        GenerationResult result = client.generate("system", "cacheable", "user");

        server.verify();
        assertThat(result.content()).isEqualTo("Generated learning material text.");
        assertThat(result.inputTokens()).isEqualTo(4200);
        assertThat(result.outputTokens()).isEqualTo(900);
    }

    @Test
    void concatenatesMultipleTextBlocksInResponseOrder() {
        // A response may split the answer across several text blocks (with non-text blocks
        // interleaved). The fix filters to text blocks and joins them with no separator, so
        // the pieces must come back concatenated in original block order -- verifying the
        // joining step, not just the single-surviving-block case above.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-sonnet-5-test",
                          "content": [
                            {"type": "text", "text": "First part. "},
                            {"type": "thinking", "thinking": "internal reasoning, no text field"},
                            {"type": "text", "text": "Second part."}
                          ],
                          "usage": {"input_tokens": 10, "output_tokens": 20}
                        }
                        """, MediaType.APPLICATION_JSON));

        SonnetGenerationClient client = new SonnetGenerationClient(builder, properties);

        GenerationResult result = client.generate("system", "cacheable", "user");

        server.verify();
        assertThat(result.content()).isEqualTo("First part. Second part.");
        assertThat(result.inputTokens()).isEqualTo(10);
        assertThat(result.outputTokens()).isEqualTo(20);
    }

    @Test
    void throwsLlmUpstreamExceptionWithUsageWhenNoBlockHasUsableTextContent() {
        // All blocks present but none usable as text (null text / non-"text" type) -- must
        // surface as an LlmUpstreamException carrying whatever usage the response reported
        // (design doc generation-failure-handling.md §②C-1: this call already succeeded and
        // was billed, so that usage must not be discarded), same failure pattern as the
        // empty-array case below, never an NPE.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-sonnet-5-test",
                          "content": [
                            {"type": "text", "text": null},
                            {"type": "thinking", "thinking": "internal reasoning, no text field"}
                          ],
                          "usage": {"input_tokens": 4200, "output_tokens": 900}
                        }
                        """, MediaType.APPLICATION_JSON));

        SonnetGenerationClient client = new SonnetGenerationClient(builder, properties);

        assertThatThrownBy(() -> client.generate("system", "cacheable", "user"))
                .isInstanceOf(LlmUpstreamException.class)
                .hasMessageContaining("no usable text content")
                .satisfies(e -> {
                    LlmUpstreamException upstream = (LlmUpstreamException) e;
                    assertThat(upstream.purpose()).isEqualTo("GENERATION_FAILED");
                    assertThat(upstream.model()).isEqualTo("claude-sonnet-5-test");
                    assertThat(upstream.inputTokens()).isEqualTo(4200);
                    assertThat(upstream.outputTokens()).isEqualTo(900);
                    assertThat(upstream.hasUsage()).isTrue();
                });
        server.verify();
    }

    @Test
    void throwsLlmUpstreamExceptionWithUsageWhenContentArrayIsEmpty() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "claude-sonnet-5-test", "content": [], "usage": {"input_tokens": 5, "output_tokens": 0}}
                        """, MediaType.APPLICATION_JSON));

        SonnetGenerationClient client = new SonnetGenerationClient(builder, properties);

        assertThatThrownBy(() -> client.generate("system", "cacheable", "user"))
                .isInstanceOf(LlmUpstreamException.class)
                .satisfies(e -> {
                    LlmUpstreamException upstream = (LlmUpstreamException) e;
                    assertThat(upstream.purpose()).isEqualTo("GENERATION_FAILED");
                    assertThat(upstream.model()).isEqualTo("claude-sonnet-5-test");
                    assertThat(upstream.inputTokens()).isEqualTo(5);
                    assertThat(upstream.outputTokens()).isEqualTo(0);
                });
        server.verify();
    }

    @Test
    void throwsLlmUpstreamExceptionWithNullUsageWhenTheResponseBodyItselfIsMissing() {
        // response == null is the one case where genuinely nothing is known -- every usage
        // field must stay null rather than NPE or fabricate a value (design §⑥).
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("null", MediaType.APPLICATION_JSON));

        SonnetGenerationClient client = new SonnetGenerationClient(builder, properties);

        assertThatThrownBy(() -> client.generate("system", "cacheable", "user"))
                .isInstanceOf(LlmUpstreamException.class)
                .satisfies(e -> {
                    LlmUpstreamException upstream = (LlmUpstreamException) e;
                    assertThat(upstream.purpose()).isEqualTo("GENERATION_FAILED");
                    assertThat(upstream.model()).isNull();
                    assertThat(upstream.inputTokens()).isNull();
                    assertThat(upstream.outputTokens()).isNull();
                    assertThat(upstream.hasUsage()).isFalse();
                });
        server.verify();
    }

    private static AnthropicProperties baseProperties() {
        AnthropicProperties properties = new AnthropicProperties();
        properties.setApiKey("test-key");
        properties.setBaseUrl("https://api.anthropic.com");
        properties.setSonnetModel("claude-sonnet-5-test");
        properties.setSonnetMaxTokens(8000);
        properties.setSonnetTemperature(0.3);
        return properties;
    }
}
