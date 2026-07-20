package com.codelearn.llm;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Mirrors AnthropicRestClientCustomizerTest — see VoyageRestClientCustomizer's Javadoc for
 * the known "applies indiscriminately to every RestClient.Builder" caveat this test does
 * not (and cannot, from a unit test) exercise.
 */
class VoyageRestClientCustomizerTest {

    @Test
    void installsARequestFactoryOnTheGivenBuilder() {
        VoyageProperties properties = new VoyageProperties();
        properties.setConnectTimeoutSeconds(2);
        properties.setReadTimeoutSeconds(9);
        VoyageRestClientCustomizer customizer = new VoyageRestClientCustomizer(properties);
        RestClient.Builder builder = mock(RestClient.Builder.class);
        when(builder.requestFactory(any())).thenReturn(builder);

        customizer.customize(builder);

        verify(builder).requestFactory(any(ClientHttpRequestFactory.class));
    }
}
