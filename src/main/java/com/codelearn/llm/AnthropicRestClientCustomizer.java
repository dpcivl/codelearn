package com.codelearn.llm;

import java.time.Duration;
import org.springframework.boot.web.client.ClientHttpRequestFactories;
import org.springframework.boot.web.client.ClientHttpRequestFactorySettings;
import org.springframework.boot.web.client.RestClientCustomizer;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Applies connect/read timeouts to Spring-managed {@code RestClient.Builder} instances.
 * {@code RestClientAutoConfiguration} invokes every {@link RestClientCustomizer} bean on
 * its prototype-scoped {@code RestClient.Builder} bean before that builder is injected
 * anywhere (e.g. into {@link HaikuSummaryClient}) — so this only ever touches
 * DI-provided builders, never a {@code RestClient.builder()} created by hand in a unit
 * test. That separation matters: {@code HaikuSummaryClientTest} binds
 * {@code MockRestServiceServer} to a hand-built builder, and a timeout-setting
 * {@code requestFactory(...)} call inside {@code HaikuSummaryClient}'s own constructor
 * would clobber that mock's request factory and break the test.
 *
 * Guards the otherwise-effectively-unbounded default timeout on the project's first (and
 * currently only) synchronous, network-calling LLM path — see design doc §2.d and the
 * Week 2 review's timeout finding. This is a basic hang-prevention safeguard, not a
 * retry policy; retries stay deferred to Week 4 (design R5).
 */
@Component
public class AnthropicRestClientCustomizer implements RestClientCustomizer {

    private final AnthropicProperties properties;

    public AnthropicRestClientCustomizer(AnthropicProperties properties) {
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
