package com.codelearn.llm;

/**
 * Thrown when a vendor (Anthropic/Voyage) call itself succeeded at the HTTP level but
 * returned a response this codebase cannot use (e.g. Sonnet answered with no usable text
 * content, or Voyage returned zero embeddings for a query) — design doc
 * generation-failure-handling.md §②B/§②C. Deliberately distinct from
 * {@link org.springframework.web.client.RestClientException}: that type covers a vendor
 * request that never got a body back at all (5xx/429/network failure), so there is no
 * usage information to carry; this type covers the case where a body did come back and may
 * still report billed token usage that would otherwise be silently discarded (the "KNOWN
 * GAP" this slice closes).
 *
 * <p>All four usage fields are nullable — a positive design choice, not an oversight, kept
 * in the same "unknown = null, never fabricated" tone as {@link LlmCostCalculator}: if the
 * response body itself was missing/unparseable, {@code model} stays null and
 * {@link #hasUsage()} reports {@code false}, so callers know not to trust the other three
 * fields either.
 *
 * <p>Named generically ("LLM upstream", not e.g. "GenerationUpstreamException") because the
 * concept — a vendor call answered but with unusable content — is not specific to the
 * generation flow; only the two call sites that throw it today (this slice's scope) are.
 */
public class LlmUpstreamException extends RuntimeException {

    private final String purpose;
    private final String model;
    private final Integer inputTokens;
    private final Integer outputTokens;

    public LlmUpstreamException(String message, String purpose, String model,
                                 Integer inputTokens, Integer outputTokens) {
        super(message);
        this.purpose = purpose;
        this.model = model;
        this.inputTokens = inputTokens;
        this.outputTokens = outputTokens;
    }

    /**
     * Matches the {@code llm_call_log.purpose} value the throwing call site would have
     * used had it succeeded, with a {@code _FAILED} suffix (e.g. {@code
     * "GENERATION_FAILED"}, {@code "QUERY_EMBEDDING_FAILED"}) — the exact string the
     * failure-path accounting in {@code service.MaterialWriter#writeFailedCallLogs} persists.
     */
    public String purpose() {
        return purpose;
    }

    public String model() {
        return model;
    }

    public Integer inputTokens() {
        return inputTokens;
    }

    public Integer outputTokens() {
        return outputTokens;
    }

    /**
     * {@code true} iff the vendor response was actually parsed far enough to know what
     * model answered — the same "do we know enough to bill this" signal
     * {@link LlmCostCalculator#estimate} already uses for its own null-model short-circuit.
     */
    public boolean hasUsage() {
        return model != null;
    }
}
