package com.codelearn.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Binds the `voyage.*` settings from application.yml. The API key is never a literal
 * here or in application.yml — it only ever comes from the VOYAGE_API_KEY env var (or
 * application-local.yml, gitignored), per CLAUDE.md's hardcoded-secret ban. Mirrors
 * {@link AnthropicProperties}'s shape.
 */
@Component
@ConfigurationProperties(prefix = "voyage")
public class VoyageProperties {

    private String apiKey = "";
    private String baseUrl = "https://api.voyageai.com";
    private String model = "voyage-code-3";
    /** Requested explicitly on every call so the response always matches code_chunk's vector(1024) column. */
    private int outputDimension = 1024;
    /** Guards the synchronous embedding call from hanging on a stalled TCP handshake. */
    private int connectTimeoutSeconds = 5;
    /** Bounds a single file-batch embedding call. */
    private int readTimeoutSeconds = 30;

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public int getOutputDimension() {
        return outputDimension;
    }

    public void setOutputDimension(int outputDimension) {
        this.outputDimension = outputDimension;
    }

    public int getConnectTimeoutSeconds() {
        return connectTimeoutSeconds;
    }

    public void setConnectTimeoutSeconds(int connectTimeoutSeconds) {
        this.connectTimeoutSeconds = connectTimeoutSeconds;
    }

    public int getReadTimeoutSeconds() {
        return readTimeoutSeconds;
    }

    public void setReadTimeoutSeconds(int readTimeoutSeconds) {
        this.readTimeoutSeconds = readTimeoutSeconds;
    }
}
