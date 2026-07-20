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
    void throwsIllegalStateWhenContentArrayIsEmpty() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "claude-3-5-haiku-20241022", "content": [], "usage": {"input_tokens": 5, "output_tokens": 0}}
                        """, MediaType.APPLICATION_JSON));

        HaikuSummaryClient client = new HaikuSummaryClient(builder, properties);

        assertThatThrownBy(() -> client.summarizeFile("Main.java", "java", "public class Main {}"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Main.java");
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

    private static AnthropicProperties baseProperties() {
        AnthropicProperties properties = new AnthropicProperties();
        properties.setApiKey("test-key");
        properties.setBaseUrl("https://api.anthropic.com");
        properties.setHaikuModel("claude-3-5-haiku-20241022");
        return properties;
    }
}
