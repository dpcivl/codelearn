package com.codelearn.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Calls the Voyage API's /v1/embeddings endpoint with voyage-code-3 to embed a batch of
 * chunk texts. Uses Spring's RestClient (already on the classpath via
 * spring-boot-starter-web) rather than a vendor SDK — same rationale as
 * {@link HaikuSummaryClient} for Anthropic: a single-endpoint POST does not need SDK
 * retry/streaming features.
 *
 * This is the project's second external LLM call (after Haiku file summarization).
 * output_dimension is requested explicitly (design §2.a/§2.f) so the response always
 * matches code_chunk's vector(1024) column regardless of the model's default dimension.
 */
@Component
public class VoyageEmbeddingRestClient implements VoyageEmbeddingClient {

    private final RestClient restClient;
    private final VoyageProperties properties;

    /**
     * Connect/read timeouts are applied to {@code restClientBuilder} upstream by
     * {@link LlmRestClientConfig}'s {@code voyageRestClientBuilder} bean, not here — see
     * that class's Javadoc for why (mirrors {@link HaikuSummaryClient}'s constructor, so
     * tests that hand-build a {@code RestClient.Builder} and bind
     * {@code MockRestServiceServer} to it are unaffected).
     */
    public VoyageEmbeddingRestClient(
            @Qualifier(LlmRestClientConfig.VOYAGE_REST_CLIENT_BUILDER) RestClient.Builder restClientBuilder,
            VoyageProperties properties) {
        this.properties = properties;
        this.restClient = restClientBuilder
                .baseUrl(properties.getBaseUrl())
                .defaultHeader("Authorization", "Bearer " + properties.getApiKey())
                .build();
    }

    @Override
    public EmbeddingBatchResult embed(List<String> texts) {
        VoyageEmbeddingResponse response = callEmbeddingsApi(texts, "document");
        if (response.data() == null || response.data().isEmpty()) {
            throw new IllegalStateException("Voyage API returned no embeddings for a batch of " + texts.size());
        }

        List<float[]> embeddings = response.data().stream()
                .sorted(Comparator.comparingInt(EmbeddingData::index))
                .map(data -> toFloatArray(data.embedding()))
                .toList();

        Integer inputTokens = response.usage() != null ? response.usage().totalTokens() : null;
        return new EmbeddingBatchResult(embeddings, response.model(), inputTokens);
    }

    @Override
    public QueryEmbeddingResult embedQuery(String text) {
        VoyageEmbeddingResponse response = callEmbeddingsApi(List.of(text), "query");
        // Usage is extracted BEFORE the data-empty check below (design doc
        // generation-failure-handling.md §②C-1, same rationale as SonnetGenerationClient):
        // callEmbeddingsApi already guarantees `response` itself is non-null here, so a 200
        // response with an empty `data` array may still report billed input tokens that
        // would otherwise be discarded by the throw.
        Integer inputTokens = response.usage() != null ? response.usage().totalTokens() : null;
        if (response.data() == null || response.data().isEmpty()) {
            throw new LlmUpstreamException(
                    "Voyage API returned no embedding for the query text",
                    "QUERY_EMBEDDING_FAILED", response.model(), inputTokens, null);
        }

        float[] embedding = toFloatArray(response.data().get(0).embedding());
        return new QueryEmbeddingResult(embedding, response.model(), inputTokens);
    }

    private VoyageEmbeddingResponse callEmbeddingsApi(List<String> texts, String inputType) {
        Map<String, Object> requestBody = Map.of(
                "model", properties.getModel(),
                "input", texts,
                "input_type", inputType,
                "output_dimension", properties.getOutputDimension());

        VoyageEmbeddingResponse response = restClient.post()
                .uri("/v1/embeddings")
                .contentType(MediaType.APPLICATION_JSON)
                .body(requestBody)
                .retrieve()
                .body(VoyageEmbeddingResponse.class);

        if (response == null) {
            throw new IllegalStateException("Voyage API returned no response body for a batch of " + texts.size());
        }
        return response;
    }

    private static float[] toFloatArray(List<Double> values) {
        float[] result = new float[values.size()];
        for (int i = 0; i < values.size(); i++) {
            result[i] = values.get(i).floatValue();
        }
        return result;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record VoyageEmbeddingResponse(String model, List<EmbeddingData> data, Usage usage) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record EmbeddingData(List<Double> embedding, int index) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Usage(@JsonProperty("total_tokens") Integer totalTokens) {
    }
}
