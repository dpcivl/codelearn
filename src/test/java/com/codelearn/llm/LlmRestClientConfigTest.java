package com.codelearn.llm;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.web.client.RestClientBuilderConfigurer;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

/**
 * Replaces AnthropicRestClientCustomizerTest/VoyageRestClientCustomizerTest (both deleted
 * along with the classes they tested — design doc week4-generation-async.md §0). Proves
 * the regression those two indiscriminate RestClientCustomizer beans were exposed to is
 * now structurally impossible: each vendor's @Bean factory method here reads only its own
 * properties and mutates only the builder instance it built for itself, so two vendors
 * configured with different timeouts end up with genuinely different,
 * independently-verifiable timeout values (previously, whichever customizer bean Spring
 * happened to apply last silently won for every RestClient in the app).
 */
class LlmRestClientConfigTest {

    private final LlmRestClientConfig config = new LlmRestClientConfig();

    @Test
    void anthropicBuilderAppliesOnlyAnthropicPropertiesTimeouts() {
        AnthropicProperties properties = new AnthropicProperties();
        properties.setConnectTimeoutSeconds(2);
        properties.setReadTimeoutSeconds(9);

        RestClient.Builder result = config.anthropicRestClientBuilder(
                new RestClientBuilderConfigurer(), properties, retryInterceptor());

        ClientHttpRequestFactory factory = requestFactoryOf(result);
        assertThat(connectTimeoutMillis(factory)).isEqualTo(2000);
        assertThat(readTimeoutMillis(factory)).isEqualTo(9000);
    }

    @Test
    void voyageBuilderAppliesOnlyVoyagePropertiesTimeouts() {
        VoyageProperties properties = new VoyageProperties();
        properties.setConnectTimeoutSeconds(4);
        properties.setReadTimeoutSeconds(17);

        RestClient.Builder result = config.voyageRestClientBuilder(
                new RestClientBuilderConfigurer(), properties, retryInterceptor());

        ClientHttpRequestFactory factory = requestFactoryOf(result);
        assertThat(connectTimeoutMillis(factory)).isEqualTo(4000);
        assertThat(readTimeoutMillis(factory)).isEqualTo(17000);
    }

    @Test
    void sonnetBuilderUsesAnthropicPropertiesSonnetSpecificTimeoutsNotTheHaikuOnes() {
        // Week 4b: Sonnet reuses AnthropicProperties (same api-key/base-url as Haiku) but
        // has its OWN connect/read timeout fields (design §0/§2.a) -- this pins down that
        // sonnetRestClientBuilder reads sonnetConnectTimeoutSeconds/sonnetReadTimeoutSeconds,
        // not the Haiku connectTimeoutSeconds/readTimeoutSeconds fields on the same object.
        AnthropicProperties properties = new AnthropicProperties();
        properties.setConnectTimeoutSeconds(1);
        properties.setReadTimeoutSeconds(2);
        properties.setSonnetConnectTimeoutSeconds(6);
        properties.setSonnetReadTimeoutSeconds(90);

        RestClient.Builder result = config.sonnetRestClientBuilder(
                new RestClientBuilderConfigurer(), properties, retryInterceptor());

        ClientHttpRequestFactory factory = requestFactoryOf(result);
        assertThat(connectTimeoutMillis(factory)).isEqualTo(6000);
        assertThat(readTimeoutMillis(factory)).isEqualTo(90000);
    }

    /**
     * Core regression proof: configuring the two vendors with different timeouts (as
     * Sonnet's future arrival in Week 4b will force — see design §0) must not make one
     * vendor's builder end up with the other's values, and must not require any ordering
     * between the two @Bean method calls.
     */
    @Test
    void anthropicAndVoyageBuildersRemainIndependentWhenConfiguredDifferently() {
        AnthropicProperties anthropicProperties = new AnthropicProperties();
        anthropicProperties.setConnectTimeoutSeconds(1);
        anthropicProperties.setReadTimeoutSeconds(5);
        VoyageProperties voyageProperties = new VoyageProperties();
        voyageProperties.setConnectTimeoutSeconds(11);
        voyageProperties.setReadTimeoutSeconds(55);

        // Voyage configured first, deliberately -- proves there is no application-order
        // dependency (the whole point of moving away from RestClientCustomizer, whose
        // "last one wins" behavior was the original bug).
        RestClient.Builder voyageResult = config.voyageRestClientBuilder(
                new RestClientBuilderConfigurer(), voyageProperties, retryInterceptor());
        RestClient.Builder anthropicResult = config.anthropicRestClientBuilder(
                new RestClientBuilderConfigurer(), anthropicProperties, retryInterceptor());

        ClientHttpRequestFactory anthropicFactory = requestFactoryOf(anthropicResult);
        ClientHttpRequestFactory voyageFactory = requestFactoryOf(voyageResult);

        assertThat(connectTimeoutMillis(anthropicFactory)).isEqualTo(1000);
        assertThat(readTimeoutMillis(anthropicFactory)).isEqualTo(5000);
        assertThat(connectTimeoutMillis(voyageFactory)).isEqualTo(11000);
        assertThat(readTimeoutMillis(voyageFactory)).isEqualTo(55000);
    }

    /**
     * Week 6 (design doc week6-retry-backoff.md §5.2): each of the three builder @Bean
     * methods must attach the shared {@link LlmRetryInterceptor} exactly once — guards
     * against both "forgot to attach" and "attached twice" (which would double every
     * retry's delay/attempt count) regressions.
     */
    @Test
    void allThreeBuildersAttachExactlyOneRetryInterceptorInstance() {
        LlmRetryInterceptor interceptor = retryInterceptor();

        RestClient.Builder anthropicResult = config.anthropicRestClientBuilder(
                new RestClientBuilderConfigurer(), new AnthropicProperties(), interceptor);
        RestClient.Builder voyageResult = config.voyageRestClientBuilder(
                new RestClientBuilderConfigurer(), new VoyageProperties(), interceptor);
        RestClient.Builder sonnetResult = config.sonnetRestClientBuilder(
                new RestClientBuilderConfigurer(), new AnthropicProperties(), interceptor);

        assertThat(interceptorsOf(anthropicResult)).containsExactly(interceptor);
        assertThat(interceptorsOf(voyageResult)).containsExactly(interceptor);
        assertThat(interceptorsOf(sonnetResult)).containsExactly(interceptor);
    }

    private static LlmRetryInterceptor retryInterceptor() {
        return new LlmRetryInterceptor(new LlmRetryProperties());
    }

    private static ClientHttpRequestFactory requestFactoryOf(RestClient.Builder builder) {
        return (ClientHttpRequestFactory) ReflectionTestUtils.getField(builder, "requestFactory");
    }

    @SuppressWarnings("unchecked")
    private static List<ClientHttpRequestInterceptor> interceptorsOf(RestClient.Builder builder) {
        return (List<ClientHttpRequestInterceptor>) ReflectionTestUtils.getField(builder, "interceptors");
    }

    private static Integer connectTimeoutMillis(ClientHttpRequestFactory factory) {
        return (Integer) ReflectionTestUtils.getField(factory, "connectTimeout");
    }

    private static Integer readTimeoutMillis(ClientHttpRequestFactory factory) {
        return (Integer) ReflectionTestUtils.getField(factory, "readTimeout");
    }
}
