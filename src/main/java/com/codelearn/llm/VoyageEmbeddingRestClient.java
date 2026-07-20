package com.codelearn.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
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
     * {@link VoyageRestClientCustomizer}, not here — see that class's Javadoc for why
     * (mirrors {@link HaikuSummaryClient}'s constructor, so tests that hand-build a
     * {@code RestClient.Builder} and bind {@code MockRestServiceServer} to it are
     * unaffected).
     */
    public VoyageEmbeddingRestClient(RestClient.Builder restClientBuilder, VoyageProperties properties) {
        this.properties = properties;
        this.restClient = restClientBuilder
                .baseUrl(properties.getBaseUrl())
                .defaultHeader("Authorization", "Bearer " + properties.getApiKey())
                .build();
    }

    @Override
    public EmbeddingBatchResult embed(List<String> texts) {
        Map<String, Object> requestBody = Map.of(
                "model", properties.getModel(),
                "input", texts,
                "input_type", "document",
                "output_dimension", properties.getOutputDimension());

        VoyageEmbeddingResponse response = restClient.post()
                .uri("/v1/embeddings")
                .contentType(MediaType.APPLICATION_JSON)
                .body(requestBody)
                .retrieve()
                .body(VoyageEmbeddingResponse.class);

        if (response == null || response.data() == null || response.data().isEmpty()) {
            throw new IllegalStateException("Voyage API returned no embeddings for a batch of " + texts.size());
        }

        List<float[]> embeddings = response.data().stream()
                .sorted(Comparator.comparingInt(EmbeddingData::index))
                .map(data -> toFloatArray(data.embedding()))
                .toList();

        Integer inputTokens = response.usage() != null ? response.usage().totalTokens() : null;
        return new EmbeddingBatchResult(embeddings, response.model(), inputTokens);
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
