package com.codelearn.llm;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Binds the {@code llm.retry.*} settings from application.yml — the single retry policy
 * shared by all three vendor-scoped {@code RestClient.Builder} beans in
 * {@link LlmRestClientConfig} (design doc week6-retry-backoff.md §1.1/§1.4/R7). A plain
 * shallow POJO, same pattern as {@link AnthropicProperties}/{@link VoyageProperties}.
 *
 * <p><b>Trust posture:</b> the defaults here are unmeasured first estimates (design §1.4),
 * not load-tested numbers — same "verify/tune after real usage" footnote already applied
 * to {@code codelearn.indexing.async.*} and the vendor timeout fields.
 */
@Component
@ConfigurationProperties(prefix = "llm.retry")
public class LlmRetryProperties {

    /** Total attempts including the first (non-retry) call. 4 = 1 initial + 3 retries. */
    private int maxAttempts = 4;
    /** Starting point for exponential backoff (attempt 1's cap), before jitter. */
    private long baseDelayMillis = 500;
    /** Exponential backoff growth factor applied per additional attempt. */
    private double multiplier = 2.0;
    /**
     * Absolute cap on any single computed delay, whether derived from exponential backoff
     * or from a vendor-supplied {@code Retry-After} header (design §1.3 rule 3 / R2 — a
     * vendor sending an unreasonably large {@code Retry-After} must not be able to block a
     * thread indefinitely).
     */
    private long maxDelayMillis = 20000;

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(int maxAttempts) {
        this.maxAttempts = maxAttempts;
    }

    public long getBaseDelayMillis() {
        return baseDelayMillis;
    }

    public void setBaseDelayMillis(long baseDelayMillis) {
        this.baseDelayMillis = baseDelayMillis;
    }

    public double getMultiplier() {
        return multiplier;
    }

    public void setMultiplier(double multiplier) {
        this.multiplier = multiplier;
    }

    public long getMaxDelayMillis() {
        return maxDelayMillis;
    }

    public void setMaxDelayMillis(long maxDelayMillis) {
        this.maxDelayMillis = maxDelayMillis;
    }
}
