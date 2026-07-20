package com.codelearn.llm;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Verifies AnthropicRestClientCustomizer wires a (timeout-bounded) request factory into
 * the builder it is given — see the class Javadoc for why this happens as a
 * RestClientCustomizer bean rather than inline in HaikuSummaryClient's constructor
 * (MockRestServiceServer compatibility).
 */
class AnthropicRestClientCustomizerTest {

    @Test
    void installsARequestFactoryOnTheGivenBuilder() {
        AnthropicProperties properties = new AnthropicProperties();
        properties.setConnectTimeoutSeconds(2);
        properties.setReadTimeoutSeconds(9);
        AnthropicRestClientCustomizer customizer = new AnthropicRestClientCustomizer(properties);
        RestClient.Builder builder = mock(RestClient.Builder.class);
        when(builder.requestFactory(any())).thenReturn(builder);

        customizer.customize(builder);

        verify(builder).requestFactory(any(ClientHttpRequestFactory.class));
    }
}
