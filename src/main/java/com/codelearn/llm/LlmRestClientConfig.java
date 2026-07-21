package com.codelearn.llm;

import java.time.Duration;
import org.springframework.boot.autoconfigure.web.client.RestClientBuilderConfigurer;
import org.springframework.boot.web.client.ClientHttpRequestFactories;
import org.springframework.boot.web.client.ClientHttpRequestFactorySettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/**
 * Produces one independently-scoped {@code RestClient.Builder} bean per LLM vendor, each
 * carrying only that vendor's own connect/read timeouts (design doc
 * week4-generation-async.md §0). Replaces the two {@code RestClientCustomizer} beans
 * ({@code AnthropicRestClientCustomizer}/{@code VoyageRestClientCustomizer}, both
 * deleted) that used to apply indiscriminately to <i>every</i> {@code RestClient.Builder}
 * Spring handed out, silently letting whichever customizer ran last decide the timeout
 * for every vendor's client — harmless only by coincidence while both vendors' defaults
 * happened to match (see the deleted classes' Javadoc history / design doc §0 for the
 * full writeup).
 *
 * <p>Each {@code @Bean} method below builds its own fresh {@code RestClient.builder()}
 * and runs it through the injected {@link RestClientBuilderConfigurer} (the same
 * app-wide message-converter customization {@code RestClientAutoConfiguration}'s own raw
 * builder bean applies — a case where a shared {@code RestClientCustomizer} IS the right
 * tool, since it is genuinely common to every consumer) before applying its own vendor's
 * timeout on top. <b>Deliberately does NOT inject Boot's raw {@code restClientBuilder}
 * bean</b>: that bean is declared {@code @ConditionalOnMissingBean} (matched by its
 * factory method's return type, {@code RestClient.Builder}), and since these two
 * {@code @Bean} methods are user configuration (processed before Boot's deferred
 * auto-configuration), their mere presence — regardless of whether they inject the raw
 * builder — makes Boot back off from registering it at all. Depending on
 * {@link RestClientBuilderConfigurer} instead (a distinct bean type nothing else here
 * defines) sidesteps that collision entirely while still reusing the exact same
 * customization Boot's own raw builder would have applied.
 *
 * <p>Week 4b adds a third vendor-scoped builder, {@code sonnetRestClientBuilder}, using
 * {@link AnthropicProperties}'s separate {@code sonnet-connect-timeout-seconds}/
 * {@code sonnet-read-timeout-seconds} fields (not the Haiku ones) — this is the concrete
 * case the design doc's §0 rationale was written for: Sonnet generation legitimately
 * needs a longer read timeout than a single Haiku file-summary call, and with three
 * independent builder beans that difference cannot leak into either other vendor.
 *
 * <p>The returned builders share no mutable state, so there is no ordering dependency and
 * no way for one vendor's settings to clobber another's.
 *
 * <p><b>Test safety unaffected:</b> unit tests that hand-build a plain
 * {@code RestClient.Builder} via {@code RestClient.builder()} (e.g.
 * {@code HaikuSummaryClientTest}) never go through this configuration class or the Spring
 * context at all — they construct the client directly, bypassing DI entirely.
 *
 * <p>Week 6 attaches the single shared {@link LlmRetryInterceptor} bean to all three
 * builders (design doc week6-retry-backoff.md §1.1) — same interceptor instance, same
 * {@link LlmRetryProperties} policy, for all three vendors, since nothing today needs a
 * per-vendor retry policy (design §1.1/R7: extend to per-vendor {@code LlmRetryProperties}
 * instances only if that becomes necessary). Applied after the timeout customization
 * above; interceptor ordering does not matter here since there is only one.
 */
@Configuration(proxyBeanMethods = false)
public class LlmRestClientConfig {

    public static final String ANTHROPIC_REST_CLIENT_BUILDER = "anthropicRestClientBuilder";
    public static final String VOYAGE_REST_CLIENT_BUILDER = "voyageRestClientBuilder";
    public static final String SONNET_REST_CLIENT_BUILDER = "sonnetRestClientBuilder";

    @Bean(ANTHROPIC_REST_CLIENT_BUILDER)
    public RestClient.Builder anthropicRestClientBuilder(RestClientBuilderConfigurer configurer,
                                                           AnthropicProperties properties,
                                                           LlmRetryInterceptor retryInterceptor) {
        return withTimeouts(configurer.configure(RestClient.builder()),
                properties.getConnectTimeoutSeconds(), properties.getReadTimeoutSeconds())
                .requestInterceptor(retryInterceptor);
    }

    @Bean(VOYAGE_REST_CLIENT_BUILDER)
    public RestClient.Builder voyageRestClientBuilder(RestClientBuilderConfigurer configurer,
                                                        VoyageProperties properties,
                                                        LlmRetryInterceptor retryInterceptor) {
        return withTimeouts(configurer.configure(RestClient.builder()),
                properties.getConnectTimeoutSeconds(), properties.getReadTimeoutSeconds())
                .requestInterceptor(retryInterceptor);
    }

    @Bean(SONNET_REST_CLIENT_BUILDER)
    public RestClient.Builder sonnetRestClientBuilder(RestClientBuilderConfigurer configurer,
                                                        AnthropicProperties properties,
                                                        LlmRetryInterceptor retryInterceptor) {
        return withTimeouts(configurer.configure(RestClient.builder()),
                properties.getSonnetConnectTimeoutSeconds(), properties.getSonnetReadTimeoutSeconds())
                .requestInterceptor(retryInterceptor);
    }

    private static RestClient.Builder withTimeouts(RestClient.Builder builder,
                                                     int connectTimeoutSeconds, int readTimeoutSeconds) {
        return builder.requestFactory(ClientHttpRequestFactories.get(
                ClientHttpRequestFactorySettings.DEFAULTS
                        .withConnectTimeout(Duration.ofSeconds(connectTimeoutSeconds))
                        .withReadTimeout(Duration.ofSeconds(readTimeoutSeconds))));
    }
}
