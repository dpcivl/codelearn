package com.codelearn.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Binds the `anthropic.*` settings from application.yml. The API key is never a literal
 * here or in application.yml — it only ever comes from the ANTHROPIC_API_KEY env var
 * (or application-local.yml, gitignored) per CLAUDE.md's hardcoded-secret ban.
 */
@Component
@ConfigurationProperties(prefix = "anthropic")
public class AnthropicProperties {

    private String apiKey = "";
    private String baseUrl = "https://api.anthropic.com";
    private String haikuModel = "claude-haiku-4-5-20251001";
    private int maxTokens = 300;
    private double temperature = 0.2;
    /** Guards the synchronous LLM call from hanging on a stalled TCP handshake. */
    private int connectTimeoutSeconds = 5;
    /** Bounds a single file-summary call; generous since this is one small request/response. */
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

    public String getHaikuModel() {
        return haikuModel;
    }

    public void setHaikuModel(String haikuModel) {
        this.haikuModel = haikuModel;
    }

    public int getMaxTokens() {
        return maxTokens;
    }

    public void setMaxTokens(int maxTokens) {
        this.maxTokens = maxTokens;
    }

    public double getTemperature() {
        return temperature;
    }

    public void setTemperature(double temperature) {
        this.temperature = temperature;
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
