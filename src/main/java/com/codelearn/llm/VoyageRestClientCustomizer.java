package com.codelearn.llm;

import java.time.Duration;
import org.springframework.boot.web.client.ClientHttpRequestFactories;
import org.springframework.boot.web.client.ClientHttpRequestFactorySettings;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Applies connect/read timeouts to Spring-managed {@code RestClient.Builder} instances,
 * for the same reason and via the same mechanism as {@link AnthropicRestClientCustomizer}
 * (see that class's Javadoc for the full explanation of why this lives in a separate
 * {@code RestClientCustomizer} bean rather than in {@link VoyageEmbeddingRestClient}'s own
 * constructor).
 *
 * <p><b>Known caveat (materializes as of Week 3, tracked in docs/backlog.md):</b>
 * {@code RestClientAutoConfiguration} invokes <i>every</i> registered
 * {@link RestClientCustomizer} bean on <i>every</i> prototype {@code RestClient.Builder} it
 * hands out — it has no notion of "this builder is for Anthropic" vs "this builder is for
 * Voyage". So both this customizer and {@link AnthropicRestClientCustomizer} run against
 * both {@link HaikuSummaryClient}'s and {@link VoyageEmbeddingRestClient}'s builders (and
 * {@link HaikuHierarchicalSummaryClient}'s), each unconditionally overwriting the other's
 * {@code requestFactory(...)} call; whichever customizer bean Spring happens to apply last
 * wins for every consumer. This is harmless today only because
 * {@link AnthropicProperties} and {@link VoyageProperties} default to the identical
 * connect/read timeout values (5s / 30s) — if they are ever tuned to different values,
 * every RestClient in the app would silently end up with whichever one applied last,
 * regardless of which vendor it actually talks to. Scoping customizers to a specific
 * consumer (e.g. distinct qualified {@code RestClient.Builder} beans) is the fix, deferred
 * to whenever a real need to diverge the two timeouts shows up — not built here to avoid
 * over-engineering a problem that is currently a no-op in practice.
 */
@Component
public class VoyageRestClientCustomizer implements RestClientCustomizer {

    private final VoyageProperties properties;

    public VoyageRestClientCustomizer(VoyageProperties properties) {
        this.properties = properties;
    }

    @Override
    public void customize(RestClient.Builder restClientBuilder) {
        restClientBuilder.requestFactory(ClientHttpRequestFactories.get(
                ClientHttpRequestFactorySettings.DEFAULTS
                        .withConnectTimeout(Duration.ofSeconds(properties.getConnectTimeoutSeconds()))
                        .withReadTimeout(Duration.ofSeconds(properties.getReadTimeoutSeconds()))));
    }
}
