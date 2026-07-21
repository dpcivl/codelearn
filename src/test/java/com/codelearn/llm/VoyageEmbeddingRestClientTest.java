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
 * Verifies the HTTP request shape + JSON response parsing of VoyageEmbeddingRestClient
 * using MockRestServiceServer — NO real network call is ever made, so this test spends
 * zero tokens and needs no VOYAGE_API_KEY (mirrors HaikuSummaryClientTest's approach for
 * the Anthropic client).
 */
class VoyageEmbeddingRestClientTest {

    @Test
    void sendsExpectedRequestAndParsesEmbeddingsInIndexOrderPlusTokenUsage() {
        VoyageProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.voyageai.com/v1/embeddings"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", "Bearer test-key"))
                .andExpect(jsonPath("$.model").value("voyage-code-3"))
                .andExpect(jsonPath("$.input_type").value("document"))
                .andExpect(jsonPath("$.output_dimension").value(1024))
                .andExpect(jsonPath("$.input[0]").value("first chunk"))
                .andExpect(jsonPath("$.input[1]").value("second chunk"))
                .andRespond(withSuccess("""
                        {
                          "model": "voyage-code-3",
                          "data": [
                            {"embedding": [0.2, 0.3], "index": 1},
                            {"embedding": [0.0, 0.1], "index": 0}
                          ],
                          "usage": {"total_tokens": 42}
                        }
                        """, MediaType.APPLICATION_JSON));

        VoyageEmbeddingRestClient client = new VoyageEmbeddingRestClient(builder, properties);

        EmbeddingBatchResult result = client.embed(List.of("first chunk", "second chunk"));

        server.verify();
        // Response data arrived out of index order (index 1 before index 0) — the client
        // must restore input order using the "index" field, not trust response order.
        assertThat(result.embeddings()).hasSize(2);
        assertThat(result.embeddings().get(0)).containsExactly(0.0f, 0.1f);
        assertThat(result.embeddings().get(1)).containsExactly(0.2f, 0.3f);
        assertThat(result.model()).isEqualTo("voyage-code-3");
        assertThat(result.inputTokens()).isEqualTo(42);
    }

    @Test
    void throwsWhenApiRespondsWithServerError() {
        VoyageProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.voyageai.com/v1/embeddings")).andRespond(withServerError());

        VoyageEmbeddingRestClient client = new VoyageEmbeddingRestClient(builder, properties);

        assertThatThrownBy(() -> client.embed(List.of("a")))
                .isInstanceOf(RestClientException.class);
        server.verify();
    }

    @Test
    void throwsWhenResponseHasNoData() {
        VoyageProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.voyageai.com/v1/embeddings"))
                .andRespond(withSuccess("""
                        {"model": "voyage-code-3", "data": [], "usage": {"total_tokens": 0}}
                        """, MediaType.APPLICATION_JSON));

        VoyageEmbeddingRestClient client = new VoyageEmbeddingRestClient(builder, properties);

        assertThatThrownBy(() -> client.embed(List.of("a")))
                .isInstanceOf(IllegalStateException.class);
        server.verify();
    }

    // --- Week 4b: query embedding (design §2.b-1/R7) ---

    @Test
    void embedQuerySendsInputTypeQueryNotDocumentAndParsesSingleEmbedding() {
        // R7: query embeddings (generation) and document embeddings (indexing) must use
        // distinct Voyage input_type values -- this pins the request-body difference
        // down so a future regression that accidentally reuses embed()'s "document" for
        // embedQuery() would fail this test.
        VoyageProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.voyageai.com/v1/embeddings"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.input_type").value("query"))
                .andExpect(jsonPath("$.input[0]").value("how does auth work"))
                .andExpect(jsonPath("$.output_dimension").value(1024))
                .andRespond(withSuccess("""
                        {
                          "model": "voyage-code-3",
                          "data": [{"embedding": [0.5, 0.6], "index": 0}],
                          "usage": {"total_tokens": 7}
                        }
                        """, MediaType.APPLICATION_JSON));

        VoyageEmbeddingRestClient client = new VoyageEmbeddingRestClient(builder, properties);

        QueryEmbeddingResult result = client.embedQuery("how does auth work");

        server.verify();
        assertThat(result.embedding()).containsExactly(0.5f, 0.6f);
        assertThat(result.model()).isEqualTo("voyage-code-3");
        assertThat(result.inputTokens()).isEqualTo(7);
    }

    @Test
    void embedQueryThrowsLlmUpstreamExceptionWithUsageWhenResponseHasNoData() {
        // Design doc generation-failure-handling.md §②C-1/§A #7: the response body did
        // come back (with real billed usage), so the failure must carry that usage instead
        // of discarding it via a bare IllegalStateException.
        VoyageProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.voyageai.com/v1/embeddings"))
                .andRespond(withSuccess("""
                        {"model": "voyage-code-3", "data": [], "usage": {"total_tokens": 7}}
                        """, MediaType.APPLICATION_JSON));

        VoyageEmbeddingRestClient client = new VoyageEmbeddingRestClient(builder, properties);

        assertThatThrownBy(() -> client.embedQuery("a query"))
                .isInstanceOf(LlmUpstreamException.class)
                .satisfies(e -> {
                    LlmUpstreamException upstream = (LlmUpstreamException) e;
                    assertThat(upstream.purpose()).isEqualTo("QUERY_EMBEDDING_FAILED");
                    assertThat(upstream.model()).isEqualTo("voyage-code-3");
                    assertThat(upstream.inputTokens()).isEqualTo(7);
                    assertThat(upstream.outputTokens()).isNull();
                    assertThat(upstream.hasUsage()).isTrue();
                });
        server.verify();
    }

    @Test
    void embedQueryInputTokensIsNullWhenTheResponseOmitsTheUsageObjectEntirely() {
        // Gap-closing test (qa-tester audit, generation-failure-handling.md slice): the
        // usage-extraction line was relocated ahead of the empty-data check in embedQuery
        // (design §②C-1) precisely so a response with no usable data can still carry
        // whatever usage IS known -- but no existing test exercised what happens when usage
        // itself is entirely absent from a successful (non-empty-data) response. Mirrors
        // SonnetGenerationClientTest's
        // "tokenCountsAreNullWhenTheResponseOmitsTheUsageObjectEntirely" for the Voyage side.
        VoyageProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.voyageai.com/v1/embeddings"))
                .andRespond(withSuccess("""
                        {"model": "voyage-code-3", "data": [{"embedding": [0.1, 0.2], "index": 0}]}
                        """, MediaType.APPLICATION_JSON));

        VoyageEmbeddingRestClient client = new VoyageEmbeddingRestClient(builder, properties);

        QueryEmbeddingResult result = client.embedQuery("a query");

        server.verify();
        assertThat(result.embedding()).containsExactly(0.1f, 0.2f);
        assertThat(result.inputTokens()).isNull();
    }

    // --- Gap-closing tests added by qa-tester (Week 3 audit) ---

    @Test
    void throwsWhenResponseBodyIsMalformedJson() {
        // Task item "Voyage non-2xx / malformed JSON error handling" -- the
        // non-2xx branch was already covered (throwsWhenApiRespondsWithServerError);
        // this covers a 200 response whose body Jackson cannot parse.
        VoyageProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.voyageai.com/v1/embeddings"))
                .andRespond(withSuccess("{not valid json at all", MediaType.APPLICATION_JSON));

        VoyageEmbeddingRestClient client = new VoyageEmbeddingRestClient(builder, properties);

        assertThatThrownBy(() -> client.embed(List.of("a")))
                .isInstanceOf(RestClientException.class);
        server.verify();
    }

    @Test
    void returnsFewerEmbeddingsThanInputsWhenVoyageRespondsWithAPartialBatch() {
        // Task item "empty embedding response / partial batch (fewer vectors than
        // inputs)". The client itself does not (and per design should not) validate
        // response-size == request-size -- that check belongs one layer up in
        // IndexingService.runEmbeddingBackfill (covered separately by
        // IndexingServiceTest#embeddingBatchSizeMismatchIsIsolatedAndDoesNotFailTheWholeRepository).
        // This test pins down the client's own passthrough behavior: it must not
        // silently pad, repeat, or error on a short response -- just return what came
        // back, unmodified in length.
        VoyageProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.voyageai.com/v1/embeddings"))
                .andRespond(withSuccess("""
                        {"model": "voyage-code-3", "data": [{"embedding": [0.1, 0.2], "index": 0}], "usage": {"total_tokens": 10}}
                        """, MediaType.APPLICATION_JSON));

        VoyageEmbeddingRestClient client = new VoyageEmbeddingRestClient(builder, properties);

        EmbeddingBatchResult result = client.embed(List.of("a", "b", "c"));

        server.verify();
        assertThat(result.embeddings()).hasSize(1);
    }

    private static VoyageProperties baseProperties() {
        VoyageProperties properties = new VoyageProperties();
        properties.setApiKey("test-key");
        properties.setBaseUrl("https://api.voyageai.com");
        properties.setModel("voyage-code-3");
        properties.setOutputDimension(1024);
        return properties;
    }
}
