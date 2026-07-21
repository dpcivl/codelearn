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

    /**
     * Week 4b generation model id. Kept as its own property (not reusing haikuModel) —
     * same pattern as haikuModel itself (design doc week4-generation-async.md §2.a):
     * verify the exact id against Anthropic's docs before any non-mocked call; wrong ids
     * cost nothing since all automated tests mock {@code GenerationClient}.
     */
    private String sonnetModel = "claude-sonnet-5";
    /**
     * Output cap for one generated learning material (design §2.a — cost defense).
     * Raised 2000 -> 8000 (design doc week6-material-display.md §②A) after real usage hit
     * this cap exactly (output_tokens=2000, mid-answer truncation) — 2000 was too tight for
     * a full study-guide-length answer. Cost impact: worst case (model uses the full cap)
     * roughly 4x's a material's max output cost; actual spend tracks the model's real
     * (usually much smaller) token count, not this ceiling, and is still logged per-call in
     * llm_call_log (Week 4c) for observation. User-approved (CLAUDE.md §2 spirit).
     */
    private int sonnetMaxTokens = 8000;
    private double sonnetTemperature = 0.3;
    /** Guards the generation call from hanging on a stalled TCP handshake. */
    private int sonnetConnectTimeoutSeconds = 5;
    /**
     * Generation takes noticeably longer than a single file summary (larger prompt +
     * larger max_tokens), so this is deliberately more generous than
     * {@link #readTimeoutSeconds} (design §2.a/§0).
     */
    private int sonnetReadTimeoutSeconds = 90;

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

    public String getSonnetModel() {
        return sonnetModel;
    }

    public void setSonnetModel(String sonnetModel) {
        this.sonnetModel = sonnetModel;
    }

    public int getSonnetMaxTokens() {
        return sonnetMaxTokens;
    }

    public void setSonnetMaxTokens(int sonnetMaxTokens) {
        this.sonnetMaxTokens = sonnetMaxTokens;
    }

    public double getSonnetTemperature() {
        return sonnetTemperature;
    }

    public void setSonnetTemperature(double sonnetTemperature) {
        this.sonnetTemperature = sonnetTemperature;
    }

    public int getSonnetConnectTimeoutSeconds() {
        return sonnetConnectTimeoutSeconds;
    }

    public void setSonnetConnectTimeoutSeconds(int sonnetConnectTimeoutSeconds) {
        this.sonnetConnectTimeoutSeconds = sonnetConnectTimeoutSeconds;
    }

    public int getSonnetReadTimeoutSeconds() {
        return sonnetReadTimeoutSeconds;
    }

    public void setSonnetReadTimeoutSeconds(int sonnetReadTimeoutSeconds) {
        this.sonnetReadTimeoutSeconds = sonnetReadTimeoutSeconds;
    }
}
