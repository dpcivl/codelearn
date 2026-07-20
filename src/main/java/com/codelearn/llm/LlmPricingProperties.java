package com.codelearn.llm;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Binds the {@code llm.pricing.models.*} settings from application.yml — a model id ->
 * per-million-token pricing map, keyed by the exact model id string a given call site
 * reports (design doc week4-generation-async.md §2.f). Deliberately a plain
 * {@code Map<String, ModelPricing>} rather than one field per vendor: model ids already
 * drift over time (see {@code AnthropicProperties}' own model-id footnotes), and a map
 * lets a new/renamed model gain a pricing entry via config alone, no code change.
 *
 * <p><b>Trust posture:</b> these are list-price defaults set at implementation time and
 * WILL drift — verify against Anthropic's/Voyage's current public pricing pages before
 * relying on any {@code estimated_cost} value for real spend decisions (same "verify
 * before trust" footnote already applied to {@code AnthropicProperties}' model ids;
 * tracked in {@code docs/backlog.md} as "[실비용 신뢰 전] 가격표 최신화 확인").
 */
@Component
@ConfigurationProperties(prefix = "llm.pricing")
public class LlmPricingProperties {

    private Map<String, ModelPricing> models = new LinkedHashMap<>();

    public Map<String, ModelPricing> getModels() {
        return models;
    }

    public void setModels(Map<String, ModelPricing> models) {
        this.models = models;
    }

    /**
     * One model's per-million-token pricing. {@code outputPerMillionTokens} is left null
     * for embedding models (Voyage), which only ever report input tokens — see
     * {@link LlmCostCalculator}'s null-safe handling.
     */
    public static class ModelPricing {

        private BigDecimal inputPerMillionTokens;
        private BigDecimal outputPerMillionTokens;

        public BigDecimal getInputPerMillionTokens() {
            return inputPerMillionTokens;
        }

        public void setInputPerMillionTokens(BigDecimal inputPerMillionTokens) {
            this.inputPerMillionTokens = inputPerMillionTokens;
        }

        public BigDecimal getOutputPerMillionTokens() {
            return outputPerMillionTokens;
        }

        public void setOutputPerMillionTokens(BigDecimal outputPerMillionTokens) {
            this.outputPerMillionTokens = outputPerMillionTokens;
        }
    }
}
