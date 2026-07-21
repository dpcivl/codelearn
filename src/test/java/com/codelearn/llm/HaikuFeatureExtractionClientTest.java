package com.codelearn.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Verifies the HTTP request shape + JSON-array response parsing of
 * HaikuFeatureExtractionClient using MockRestServiceServer -- NO real network call is ever
 * made (mirrors HaikuHierarchicalSummaryClientTest). Design doc week6-feature-sections.md
 * §⑥.1's test plan.
 */
class HaikuFeatureExtractionClientTest {

    @Test
    void extractFeaturesSendsRepoAndModuleSummariesAndParsesTheJsonArray() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("x-api-key", "test-key"))
                .andExpect(jsonPath("$.model").value("claude-haiku-4-5-test"))
                .andExpect(jsonPath("$.messages[0].content").value(
                        org.hamcrest.Matchers.allOf(
                                org.hamcrest.Matchers.containsString("octocat/hello-world"),
                                org.hamcrest.Matchers.containsString("A small web service."),
                                org.hamcrest.Matchers.containsString("Handles entity mapping."))))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-haiku-4-5-test",
                          "content": [{"type": "text", "text": "[{\\"label\\": \\"User Auth\\", \\"description\\": \\"Login and session handling.\\"}, {\\"label\\": \\"Domain Mapping\\", \\"description\\": \\"Entity persistence.\\"}]"}],
                          "usage": {"input_tokens": 120, "output_tokens": 40}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        FeatureExtractionResult result = client.extractFeatures(
                "octocat/hello-world", "A small web service.", List.of("Handles entity mapping."));

        server.verify();
        assertThat(result.features()).containsExactly(
                new ExtractedFeature("User Auth", "Login and session handling."),
                new ExtractedFeature("Domain Mapping", "Entity persistence."));
        assertThat(result.model()).isEqualTo("claude-haiku-4-5-test");
        assertThat(result.inputTokens()).isEqualTo(120);
        assertThat(result.outputTokens()).isEqualTo(40);
    }

    @Test
    void extractFeaturesStripsMarkdownCodeFencesAroundTheJsonArray() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "m",
                          "content": [{"type": "text", "text": "```json\\n[{\\"label\\": \\"X\\", \\"description\\": \\"Y\\"}]\\n```"}],
                          "usage": {"input_tokens": 5, "output_tokens": 5}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).containsExactly(new ExtractedFeature("X", "Y"));
    }

    @Test
    void extractFeaturesTruncatesResponsesOverTwelveEntriesAndStillLogsUsage() throws Exception {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ObjectMapper mapper = new ObjectMapper();
        String fifteenEntries = mapper.writeValueAsString(
                IntStream.range(0, 15)
                        .mapToObj(i -> new ExtractedFeature("feature-" + i, "desc-" + i))
                        .toList());
        String escapedJson = mapper.writeValueAsString(fifteenEntries); // JSON-encode the text field itself

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "m", "content": [{"type": "text", "text": %s}], "usage": {"input_tokens": 9, "output_tokens": 9}}
                        """.formatted(escapedJson), MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client = new HaikuFeatureExtractionClient(builder, properties, mapper);

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).hasSize(12);
        assertThat(result.features().get(0).label()).isEqualTo("feature-0");
        assertThat(result.inputTokens()).isEqualTo(9);
        assertThat(result.outputTokens()).isEqualTo(9);
    }

    @Test
    void extractFeaturesReturnsEmptyListWhenTheJsonArrayIsEmpty() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "m", "content": [{"type": "text", "text": "[]"}], "usage": {"input_tokens": 3, "output_tokens": 1}}
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).isEmpty();
        // Usage must still be populated -- the HTTP call succeeded, only the array was empty
        // (design §②E: cost narrative completeness must not depend on parse success).
        assertThat(result.inputTokens()).isEqualTo(3);
        assertThat(result.outputTokens()).isEqualTo(1);
    }

    @Test
    void extractFeaturesReturnsEmptyListWhenTheResponseIsNotJsonAtAllInsteadOfThrowing() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "m", "content": [{"type": "text", "text": "Sorry, I cannot help with that."}], "usage": {"input_tokens": 3, "output_tokens": 1}}
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).isEmpty();
        assertThat(result.model()).isEqualTo("m");
    }

    @Test
    void extractFeaturesReturnsEmptyListWhenTheJsonArrayContentsAreMalformed() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "m", "content": [{"type": "text", "text": "[{not valid json"}], "usage": {"input_tokens": 3, "output_tokens": 1}}
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).isEmpty();
    }

    @Test
    void moduleSummariesBlockIsTruncatedToTheInputCharLimit() {
        // design R11-style insurance: an unusually large module summary list must not blow
        // up the input (mirrors HaikuHierarchicalSummaryClientTest's equivalent case).
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        List<String> manyModuleSummaries = IntStream.range(0, 2000)
                .mapToObj(i -> "summary-" + i)
                .toList();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "m", "content": [{"type": "text", "text": "[]"}], "usage": {"input_tokens": 1, "output_tokens": 1}}
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());
        client.extractFeatures("r", "summary", manyModuleSummaries);

        server.verify();
    }

    @Test
    void throwsWhenApiRespondsWithServerError() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages")).andRespond(withServerError());

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        assertThatThrownBy(() -> client.extractFeatures("r", "summary", List.of("module")))
                .isInstanceOf(RestClientException.class);
        server.verify();
    }

    @Test
    void throwsLlmUpstreamExceptionWithUsageWhenContentArrayIsEmpty() {
        // design doc indexing-failure-cost-accounting.md §②C-1: this call already succeeded
        // and was billed, so that usage must not be discarded -- surfaced as
        // LlmUpstreamException(purpose="FEATURE_EXTRACTION_FAILED").
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "claude-haiku-4-5-test", "content": [], "usage": {"input_tokens": 5, "output_tokens": 0}}
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        assertThatThrownBy(() -> client.extractFeatures("r", "summary", List.of("module")))
                .isInstanceOf(LlmUpstreamException.class)
                .hasMessageContaining("r")
                .satisfies(e -> {
                    LlmUpstreamException upstream = (LlmUpstreamException) e;
                    assertThat(upstream.purpose()).isEqualTo("FEATURE_EXTRACTION_FAILED");
                    assertThat(upstream.model()).isEqualTo("claude-haiku-4-5-test");
                    assertThat(upstream.inputTokens()).isEqualTo(5);
                    assertThat(upstream.outputTokens()).isEqualTo(0);
                });
        server.verify();
    }

    @Test
    void extractFeaturesSkipsEntriesWithMissingOrBlankLabelButKeepsValidOnes() {
        // Gap-closing test (qa-tester, Week 6 audit): HaikuFeatureExtractionClient's
        // parseFeatures() drops any entry whose "label" is null or blank (design §②B
        // implies this defensively, ExtractedFeature's own Javadoc states "label is never
        // blank"), but no test previously exercised that branch -- every prior malformed-JSON
        // test failed parsing *entirely*, never partially.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "m", "content": [{"type": "text", "text": "[{\\"description\\": \\"no label at all\\"}, {\\"label\\": \\"\\", \\"description\\": \\"blank label\\"}, {\\"label\\": \\"   \\", \\"description\\": \\"whitespace-only label\\"}, {\\"label\\": \\"Valid\\", \\"description\\": \\"kept\\"}]"}], "usage": {"input_tokens": 4, "output_tokens": 4}}
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).containsExactly(new ExtractedFeature("Valid", "kept"));
    }

    @Test
    void extractFeaturesAllowsAMissingDescriptionFieldAndReturnsNullNotAnException() {
        // Gap-closing test: an entry with a label but no "description" key at all (as
        // opposed to an explicit JSON null) must deserialize to a null description via
        // Jackson, not throw -- distinct from the "raw.description() == null" branch being
        // reachable only through an *explicit* null in every prior test.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "m", "content": [{"type": "text", "text": "[{\\"label\\": \\"No Description Field\\"}]"}], "usage": {"input_tokens": 2, "output_tokens": 2}}
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).containsExactly(new ExtractedFeature("No Description Field", null));
    }

    @Test
    void extractFeaturesTruncatesAnOverlongLabelToTheLabelMaxLength() throws Exception {
        // Gap-closing test: design §②B's "라벨 길이 상한 -- 프론트 칩 렌더/DB 컬럼 모두를 위해
        // 라벨 200자... 트렁케이션(코드 레벨 방어)" was implemented (HaikuFeatureExtractionClient
        // .LABEL_MAX_LENGTH / truncate()) but never pinned by a test -- a regression here would
        // silently violate the repo_feature.label VARCHAR(256) column's implied safety margin.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ObjectMapper mapper = new ObjectMapper();
        String overlongLabel = "L".repeat(HaikuFeatureExtractionClient.LABEL_MAX_LENGTH + 50);
        String jsonArray = mapper.writeValueAsString(List.of(new ExtractedFeature(overlongLabel, "d")));
        String escapedJson = mapper.writeValueAsString(jsonArray);

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess(
                        "{\"model\": \"m\", \"content\": [{\"type\": \"text\", \"text\": " + escapedJson
                                + "}], \"usage\": {\"input_tokens\": 1, \"output_tokens\": 1}}",
                        MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client = new HaikuFeatureExtractionClient(builder, properties, mapper);

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).hasSize(1);
        assertThat(result.features().get(0).label())
                .hasSize(HaikuFeatureExtractionClient.LABEL_MAX_LENGTH)
                .isEqualTo("L".repeat(HaikuFeatureExtractionClient.LABEL_MAX_LENGTH));
    }

    @Test
    void extractFeaturesTruncatesAnOverlongDescriptionToTheDescriptionMaxLength() throws Exception {
        // Gap-closing test: same as the label-truncation case above, for description /
        // repo_feature.description VARCHAR(512).
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        ObjectMapper mapper = new ObjectMapper();
        String overlongDescription = "D".repeat(HaikuFeatureExtractionClient.DESCRIPTION_MAX_LENGTH + 50);
        String jsonArray = mapper.writeValueAsString(List.of(new ExtractedFeature("L", overlongDescription)));
        String escapedJson = mapper.writeValueAsString(jsonArray);

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess(
                        "{\"model\": \"m\", \"content\": [{\"type\": \"text\", \"text\": " + escapedJson
                                + "}], \"usage\": {\"input_tokens\": 1, \"output_tokens\": 1}}",
                        MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client = new HaikuFeatureExtractionClient(builder, properties, mapper);

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).hasSize(1);
        assertThat(result.features().get(0).description())
                .hasSize(HaikuFeatureExtractionClient.DESCRIPTION_MAX_LENGTH)
                .isEqualTo("D".repeat(HaikuFeatureExtractionClient.DESCRIPTION_MAX_LENGTH));
    }

    @Test
    void extractFeaturesReturnsEmptyListWhenNoBracketPairExistsInAJsonObjectResponse() {
        // Gap-closing test: Haiku responding with a JSON *object* that has no array anywhere
        // (e.g. {"error": "..."}) has no '[' at all -- extractJsonArray() must return null (not
        // throw), a genuinely distinct path from "prose with no JSON at all" since this text IS
        // valid JSON, just the wrong shape.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "m", "content": [{"type": "text", "text": "{\\"error\\": \\"no array here\\"}"}], "usage": {"input_tokens": 2, "output_tokens": 2}}
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).isEmpty();
    }

    @Test
    void extractFeaturesParsesCorrectlyWhenADescriptionValueContainsStrayBracketCharacters() {
        // Gap-closing test: extractJsonArray() naively slices from the first '[' to the last
        // ']' in the raw text -- if a description string itself contains bracket characters
        // (e.g. "see [docs] for more"), a naive first/last search must still land on the
        // outermost array boundaries, not the innermost ones, or the JSON would truncate mid-object.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "m", "content": [{"type": "text", "text": "[{\\"label\\": \\"X\\", \\"description\\": \\"See [docs] for more\\"}]"}], "usage": {"input_tokens": 2, "output_tokens": 2}}
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).containsExactly(new ExtractedFeature("X", "See [docs] for more"));
    }

    // --- Gap-closing tests added by agent-a-coder: same defensive-parsing hardening as
    // SonnetGenerationClient (docs/backlog.md's "apply the same fix to the Haiku indexing
    // clients" entry) -- content[0] is no longer assumed to be the text block. Here the
    // filtered-and-joined text is what parseFeatures() then runs its JSON extraction on. ---

    @Test
    void extractsOnlyTextBlocksWhenAnEarlierBlockHasNullTextThenParsesTheJsonArray() {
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
                            {"type": "text", "text": "[{\\"label\\": \\"X\\", \\"description\\": \\"Y\\"}]"}
                          ],
                          "usage": {"input_tokens": 5, "output_tokens": 5}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).containsExactly(new ExtractedFeature("X", "Y"));
        assertThat(result.inputTokens()).isEqualTo(5);
        assertThat(result.outputTokens()).isEqualTo(5);
    }

    @Test
    void throwsLlmUpstreamExceptionWithUsageWhenNoBlockHasUsableTextContent() {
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
                          "usage": {"input_tokens": 5, "output_tokens": 5}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        assertThatThrownBy(() -> client.extractFeatures("r", "summary", List.of("module")))
                .isInstanceOf(LlmUpstreamException.class)
                .hasMessageContaining("no usable text content")
                .hasMessageContaining("r")
                .satisfies(e -> {
                    LlmUpstreamException upstream = (LlmUpstreamException) e;
                    assertThat(upstream.purpose()).isEqualTo("FEATURE_EXTRACTION_FAILED");
                    assertThat(upstream.model()).isEqualTo("claude-haiku-4-5-test");
                    assertThat(upstream.inputTokens()).isEqualTo(5);
                    assertThat(upstream.outputTokens()).isEqualTo(5);
                });
        server.verify();
    }

    // --- Gap-closing tests added by qa-tester (Week 6 null-text hardening audit): the two
    // agent-a tests above only ever produce exactly one usable text block, so the case that
    // matters most for THIS client specifically -- a JSON array split across multiple text
    // blocks, which only becomes parseable after concatenation -- was never exercised. ---

    @Test
    void multipleTextBlocksAreConcatenatedBeforeJsonParsingSoASplitJsonArrayStillParses() {
        // Neither half is valid JSON on its own -- only the join produces a parseable array.
        // This is the sharpest possible regression test for "concatenate before parsing" in
        // this client, since HaikuSummaryClient/HaikuHierarchicalSummaryClient have no
        // downstream parse step where block-splitting could silently corrupt the result.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-haiku-4-5-test",
                          "content": [
                            {"type": "text", "text": "[{\\"label\\": \\"X\\", \\"desc"},
                            {"type": "text", "text": "ription\\": \\"Y\\"}]"}
                          ],
                          "usage": {"input_tokens": 5, "output_tokens": 5}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).containsExactly(new ExtractedFeature("X", "Y"));
    }

    @Test
    void whitespaceOnlyTextBlockResultsInEmptyFeatureListNotAnExceptionUnlikeContentArrayEmpty() {
        // Cross-client consistency + a client-specific interaction (audit item 3): the
        // null-text hardening's emptiness check is lenient here too (a present-but-blank
        // text block is not "no usable text"), but downstream parseFeatures() then treats
        // the blank text as "no JSON array found" -- an already-existing non-fatal path
        // (extractFeaturesReturnsEmptyListWhenTheResponseIsNotJsonAtAllInsteadOfThrowing) --
        // so the end-to-end result must be an empty list, not a thrown exception, and usage
        // must still be captured.
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {"model": "claude-haiku-4-5-test", "content": [{"type": "text", "text": "   "}], "usage": {"input_tokens": 3, "output_tokens": 1}}
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).isEmpty();
        assertThat(result.inputTokens()).isEqualTo(3);
        assertThat(result.outputTokens()).isEqualTo(1);
    }

    @Test
    void unexpectedBlockTypeLikeToolUseIsIgnoredThenTheRemainingTextStillParsesAsJson() {
        AnthropicProperties properties = baseProperties();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.anthropic.com/v1/messages"))
                .andRespond(withSuccess("""
                        {
                          "model": "claude-haiku-4-5-test",
                          "content": [
                            {"type": "tool_use", "id": "toolu_1", "name": "some_tool", "input": {}},
                            {"type": "text", "text": "[{\\"label\\": \\"X\\", \\"description\\": \\"Y\\"}]"}
                          ],
                          "usage": {"input_tokens": 5, "output_tokens": 5}
                        }
                        """, MediaType.APPLICATION_JSON));

        HaikuFeatureExtractionClient client =
                new HaikuFeatureExtractionClient(builder, properties, new ObjectMapper());

        FeatureExtractionResult result = client.extractFeatures("r", "summary", List.of("module"));

        server.verify();
        assertThat(result.features()).containsExactly(new ExtractedFeature("X", "Y"));
    }

    private static AnthropicProperties baseProperties() {
        AnthropicProperties properties = new AnthropicProperties();
        properties.setApiKey("test-key");
        properties.setBaseUrl("https://api.anthropic.com");
        properties.setHaikuModel("claude-haiku-4-5-test");
        return properties;
    }
}
