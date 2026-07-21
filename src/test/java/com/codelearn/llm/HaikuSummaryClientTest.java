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
 * Verifies the HTTP request shape + JSON response parsing of HaikuSummaryClient using
 * MockRestServiceServer — NO real network call is ever made, so this test spends zero
 * tokens and needs no ANTHROPIC_API_KEY.
 */
class HaikuSummaryClientTest {

    @Test
    void sendsExpectedRequestAndParsesSummaryPlusTokenUsage() {
        AnthropicProperties properties = new AnthropicProperties();
        properties.setApiKey("test-key");
        properties.setBaseUrl("https://api.anthropic.com");
        properties.setHaikuModel("claude-3-5-haiku-20241022");

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-api-key", "test-key"))
                .andExpect(header("anthropic-version", "2023-06-01"))
                .andExpect(jsonPath("$.model").value("claude-3-5-haiku-20241022"))
                .andExpect(jsonPath("$.messages[0].content").value(
                        org.hamcrest.Matchers.containsString("Main.java")))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-3-5-haiku-20241022",
                          "content": [{"type": "text", "text": "Entry point that starts the app."}],
                          "usage": {"input_tokens": 123, "output_tokens": 17}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuSummaryClient client = new HaikuSummaryClient(builder, properties);

        SummaryResult result = client.summarizeFile("Main.java", "java", "public class Main {}");

        server.verify();
        assertThat(result.summaryText()).isEqualTo("Entry point that starts the app.");
        assertThat(result.model()).isEqualTo("claude-3-5-haiku-20241022");
        assertThat(result.inputTokens()).isEqualTo(123);
        assertThat(result.outputTokens()).isEqualTo(17);
    }

    // --- Gap-closing tests added by qa-tester: the error/malformed-response paths of
    // HaikuSummaryClient (design §3-6f / R5 "call failure -> skip that file") were never
    // exercised at all — only the happy path was tested. IndexingService relies on these
    // failures surfacing as exceptions so the per-file catch block can skip the file. ---

    @Test
    void throwsWhenApiRespondsWithServerError() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withServerError());

        HaikuSummaryClient client = new HaikuSummaryClient(builder, properties);

        assertThatThrownBy(() -> client.summarizeFile("Main.java", "java", "public class Main {}"))
                .isInstanceOf(RestClientException.class);
        server.verify();
    }

    @Test
    void throwsWhenResponseBodyIsMalformedJson() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("{ this is not valid json", MediaType.APPLICATION_JSON));

        HaikuSummaryClient client = new HaikuSummaryClient(builder, properties);

        assertThatThrownBy(() -> client.summarizeFile("Main.java", "java", "public class Main {}"))
                .isInstanceOf(RestClientException.class);
        server.verify();
    }

    @Test
    void throwsLlmUpstreamExceptionWithUsageWhenContentArrayIsEmpty() {
        // design doc indexing-failure-cost-accounting.md §②C-1: this call already succeeded
        // and was billed, so that usage must not be discarded -- surfaced as
        // LlmUpstreamException(purpose="FILE_SUMMARY_FAILED"), not a bare IllegalStateException.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "claude-3-5-haiku-20241022", "content": [], "usage": {"input_tokens": 5, "output_tokens": 0}}
                        """, MediaType.APPLICATION_JSON));

        HaikuSummaryClient client = new HaikuSummaryClient(builder, properties);

        assertThatThrownBy(() -> client.summarizeFile("Main.java", "java", "public class Main {}"))
                .isInstanceOf(LlmUpstreamException.class)
                .hasMessageContaining("Main.java")
                .satisfies(e -> {
                    LlmUpstreamException upstream = (LlmUpstreamException) e;
                    assertThat(upstream.purpose()).isEqualTo("FILE_SUMMARY_FAILED");
                    assertThat(upstream.model()).isEqualTo("claude-3-5-haiku-20241022");
                    assertThat(upstream.inputTokens()).isEqualTo(5);
                    assertThat(upstream.outputTokens()).isEqualTo(0);
                    assertThat(upstream.hasUsage()).isTrue();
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

        HaikuSummaryClient client = new HaikuSummaryClient(builder, properties);

        assertThatThrownBy(() -> client.summarizeFile("Main.java", "java", "public class Main {}"))
                .isInstanceOf(LlmUpstreamException.class)
                .satisfies(e -> {
                    LlmUpstreamException upstream = (LlmUpstreamException) e;
                    assertThat(upstream.purpose()).isEqualTo("FILE_SUMMARY_FAILED");
                    assertThat(upstream.model()).isNull();
                    assertThat(upstream.inputTokens()).isNull();
                    assertThat(upstream.outputTokens()).isNull();
                    assertThat(upstream.hasUsage()).isFalse();
                });
        server.verify();
    }

    @Test
    void whitespaceOnlySummaryTextIsStrippedToEmptyStringNotRejected() {
        // Documents current (lenient) behavior: HaikuSummaryClient does not validate
        // summary content beyond "content array non-empty" — a whitespace-only summary
        // text is stripped and passed through as an empty string, not treated as an
        // error. IndexingService/FileIndexWriter have no additional validation either,
        // so an all-whitespace Haiku response would silently become an empty file_summary
        // row. Flagged as a QA observation, not fixed here (test-only agent).
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "claude-3-5-haiku-20241022", "content": [{"type": "text", "text": "   "}], "usage": {"input_tokens": 5, "output_tokens": 1}}
                        """, MediaType.APPLICATION_JSON));

        HaikuSummaryClient client = new HaikuSummaryClient(builder, properties);

        SummaryResult result = client.summarizeFile("Main.java", "java", "public class Main {}");

        assertThat(result.summaryText()).isEmpty();
        server.verify();
    }

    // --- Gap-closing tests added by agent-a-coder: same defensive-parsing hardening as
    // SonnetGenerationClient (docs/backlog.md's "apply the same fix to the Haiku indexing
    // clients" entry) -- content[0] is no longer assumed to be the text block. ---

    @Test
    void extractsOnlyTextBlocksWhenAnEarlierBlockHasNullText() {
        // Regression test mirroring SonnetGenerationClientTest
        // #extractsOnlyTextBlocksWhenAnEarlierBlockHasNullText: a real response mixing a
        // type="text"/text=null block and a "thinking" block ahead of the real answer must
        // not NPE, and must skip straight to the usable text.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-3-5-haiku-20241022",
                          "content": [
                            {"type": "text", "text": null},
                            {"type": "thinking", "thinking": "internal reasoning, no text field"},
                            {"type": "text", "text": "Entry point that starts the app."}
                          ],
                          "usage": {"input_tokens": 123, "output_tokens": 17}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuSummaryClient client = new HaikuSummaryClient(builder, properties);

        SummaryResult result = client.summarizeFile("Main.java", "java", "public class Main {}");

        server.verify();
        assertThat(result.summaryText()).isEqualTo("Entry point that starts the app.");
        assertThat(result.inputTokens()).isEqualTo(123);
        assertThat(result.outputTokens()).isEqualTo(17);
    }

    @Test
    void throwsLlmUpstreamExceptionWithUsageWhenNoBlockHasUsableTextContent() {
        // All blocks present but none usable as text (null text / non-"text" type) -- must
        // surface as an LlmUpstreamException carrying whatever usage the response reported
        // (design doc indexing-failure-cost-accounting.md §②C-1), never an NPE, never a
        // bare IllegalStateException that would discard the already-billed usage.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-3-5-haiku-20241022",
                          "content": [
                            {"type": "text", "text": null},
                            {"type": "thinking", "thinking": "internal reasoning, no text field"}
                          ],
                          "usage": {"input_tokens": 123, "output_tokens": 17}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuSummaryClient client = new HaikuSummaryClient(builder, properties);

        assertThatThrownBy(() -> client.summarizeFile("Main.java", "java", "public class Main {}"))
                .isInstanceOf(LlmUpstreamException.class)
                .hasMessageContaining("no usable text content")
                .hasMessageContaining("Main.java")
                .satisfies(e -> {
                    LlmUpstreamException upstream = (LlmUpstreamException) e;
                    assertThat(upstream.purpose()).isEqualTo("FILE_SUMMARY_FAILED");
                    assertThat(upstream.model()).isEqualTo("claude-3-5-haiku-20241022");
                    assertThat(upstream.inputTokens()).isEqualTo(123);
                    assertThat(upstream.outputTokens()).isEqualTo(17);
                });
        server.verify();
    }

    // --- Gap-closing tests added by qa-tester (Week 6 null-text hardening audit): the two
    // agent-a tests above only ever produce exactly one usable text block (preceded by junk
    // blocks), so the "multiple real text blocks" and "blank vs. null" corners of the filter
    // were never actually exercised. ---

    @Test
    void multipleTextBlocksAreConcatenatedInArrayOrderNotJustTheFirstUsableOne() {
        // Boundary case the two agent-a tests never hit: TWO usable text blocks, not one.
        // Collectors.joining() with no separator means block order in the array directly
        // determines the final string -- if the filter/stream ever reordered or deduped,
        // this would catch it.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-3-5-haiku-20241022",
                          "content": [
                            {"type": "text", "text": "Part one. "},
                            {"type": "thinking", "thinking": "internal reasoning, no text field"},
                            {"type": "text", "text": "Part two."}
                          ],
                          "usage": {"input_tokens": 10, "output_tokens": 5}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuSummaryClient client = new HaikuSummaryClient(builder, properties);

        SummaryResult result = client.summarizeFile("Main.java", "java", "public class Main {}");

        server.verify();
        assertThat(result.summaryText()).isEqualTo("Part one. Part two.");
    }

    @Test
    void onlyEmptyStringTextBlockIsAcceptedNotRejectedAsMissingText() {
        // Distinguishes the filter's null-check (block.text() != null) from a blank-check:
        // an explicit "" is a genuinely different JSON value than a missing/null text field,
        // and must still count as a "usable" block (textBlocks list is non-empty), unlike
        // the all-null-or-non-text case which throws.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "claude-3-5-haiku-20241022", "content": [{"type": "text", "text": ""}], "usage": {"input_tokens": 5, "output_tokens": 0}}
                        """, MediaType.APPLICATION_JSON));

        HaikuSummaryClient client = new HaikuSummaryClient(builder, properties);

        SummaryResult result = client.summarizeFile("Main.java", "java", "public class Main {}");

        server.verify();
        assertThat(result.summaryText()).isEmpty();
    }

    @Test
    void unexpectedBlockTypeLikeToolUseIsIgnoredJustLikeThinking() {
        // The filter is type=="text", not "type != thinking" -- any non-"text" type
        // (tool_use, redacted_thinking, server_tool_use, ...) must be skipped the same way.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-3-5-haiku-20241022",
                          "content": [
                            {"type": "tool_use", "id": "toolu_1", "name": "some_tool", "input": {}},
                            {"type": "text", "text": "Answer despite an unrelated tool_use block."}
                          ],
                          "usage": {"input_tokens": 10, "output_tokens": 5}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuSummaryClient client = new HaikuSummaryClient(builder, properties);

        SummaryResult result = client.summarizeFile("Main.java", "java", "public class Main {}");

        server.verify();
        assertThat(result.summaryText()).isEqualTo("Answer despite an unrelated tool_use block.");
    }

    private static AnthropicProperties baseProperties() {
        AnthropicProperties properties = new AnthropicProperties();
        properties.setApiKey("test-key");
        properties.setBaseUrl("https://api.anthropic.com");
        properties.setHaikuModel("claude-3-5-haiku-20241022");
        return properties;
    }
}
