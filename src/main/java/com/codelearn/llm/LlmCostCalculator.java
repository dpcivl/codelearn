package com.codelearn.llm;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.springframework.stereotype.Component;

/**
 * Pure function: {@code (model, inputTokens, outputTokens) -> estimated USD cost}, backed
 * by {@link LlmPricingProperties} (design doc week4-generation-async.md §2.f). Every
 * {@code llm_call_log} write site (Haiku file/module/repo summaries, Voyage indexing +
 * query embeddings, Sonnet generation) calls this instead of embedding a pricing literal
 * of its own — the goal is exactly one place in the codebase that knows the arithmetic,
 * and zero magic numbers scattered across the writer classes.
 *
 * <p><b>Unknown model = null, never a fabricated number.</b> If {@code model} is null or
 * has no entry in {@code llm.pricing.models} (e.g. a config typo, a brand-new model id not
 * yet priced, or — in tests — a deliberately fake model string), {@link #estimate} returns
 * {@code null} rather than guessing or throwing. Callers persist that {@code null}
 * straight into {@code llm_call_log.estimated_cost} (nullable column, same "we genuinely
 * don't know" semantics W2/W3 already used for the whole column before this slice).
 *
 * <p>Forward-only (design §2.f resolved item 7): this calculator is only ever invoked at
 * write time for new rows. Existing pre-Week-4c rows keep their NULL estimated_cost
 * forever — no backfill migration exists or is planned by this slice.
 */
@Component
public class LlmCostCalculator {

    private static final BigDecimal ONE_MILLION = BigDecimal.valueOf(1_000_000);
    private static final int RESULT_SCALE = 6; // matches llm_call_log.estimated_cost numeric(10,6)

    private final LlmPricingProperties pricingProperties;

    public LlmCostCalculator(LlmPricingProperties pricingProperties) {
        this.pricingProperties = pricingProperties;
    }

    /**
     * @param model        the exact model id string the call reported (e.g.
     *                      {@code "claude-sonnet-5"}) — must match an
     *                      {@code llm.pricing.models} key exactly, no fuzzy/prefix
     *                      matching (a mismatch is treated as "unknown model", not an
     *                      error)
     * @param inputTokens  nullable; treated as zero cost contribution if null
     * @param outputTokens nullable (e.g. embedding calls never have output tokens);
     *                      treated as zero cost contribution if null
     * @return the estimated cost in USD, scaled to 6 decimal places (matching the
     *         {@code numeric(10,6)} column), or {@code null} if {@code model} is null or
     *         unpriced
     */
    public BigDecimal estimate(String model, Integer inputTokens, Integer outputTokens) {
        if (model == null) {
            return null;
        }
        LlmPricingProperties.ModelPricing pricing = pricingProperties.getModels().get(model);
        if (pricing == null) {
            return null;
        }
        BigDecimal inputCost = costFor(inputTokens, pricing.getInputPerMillionTokens());
        BigDecimal outputCost = costFor(outputTokens, pricing.getOutputPerMillionTokens());
        return inputCost.add(outputCost).setScale(RESULT_SCALE, RoundingMode.HALF_UP);
    }

    private static BigDecimal costFor(Integer tokens, BigDecimal perMillionTokens) {
        if (tokens == null || tokens == 0 || perMillionTokens == null) {
            return BigDecimal.ZERO;
        }
        return perMillionTokens.multiply(BigDecimal.valueOf(tokens))
                // Extra precision kept through this intermediate division; the final
                // add(...).setScale(RESULT_SCALE, ...) above is what actually rounds to
                // the persisted precision.
                .divide(ONE_MILLION, RESULT_SCALE + 4, RoundingMode.HALF_UP);
    }
}
